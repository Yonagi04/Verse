package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingRemoteUnbindMode;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindResult;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingPromoUsageDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingPromoUsageMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentCommand;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 订阅核心状态机、履约订阅联动与远程解约补偿单测。
 */
class BillingSubscriptionStateMachineAndUnbindTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-20T02:00:00Z"), SHANGHAI);

    @Test
    void remoteUnbindExecutorHandlesConfirmedAlreadyUnboundRetryAndUnconfiguredGateway() {
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingGatewayRegistry registry = mock(BillingGatewayRegistry.class);
        BillingSubscriptionTxService txService = mock(BillingSubscriptionTxService.class);
        RecurringPaymentGateway gateway = mock(RecurringPaymentGateway.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        BillingRemoteUnbindExecutor executor = new BillingRemoteUnbindExecutor(
                subMapper, registry, txService, meterRegistry);

        BillingSubscriptionDO sub = sampleSub("SUB_1", BillingSubscriptionStatus.CANCELED_AT_PERIOD_END, "STRIPE");
        sub.setPendingRemoteUnbind(1);
        sub.setRemoteUnbindMode(BillingRemoteUnbindMode.IMMEDIATE.name());
        sub.setProviderLatestInvoiceId("in_open_1");
        sub.setRemoteUnbindRetryCount(4);

        // 1. CONFIRMED -> markRemoteUnboundTx
        when(registry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(gateway);
        when(gateway.unbindSubscription(any(GatewayUnbindCommand.class))).thenReturn(GatewayUnbindResult.confirmed());
        executor.executeUnbind(sub);
        verify(txService).markRemoteUnboundTx("SUB_1", 1L);

        // 2. ALREADY_UNBOUND -> markRemoteUnboundTx
        when(gateway.unbindSubscription(any(GatewayUnbindCommand.class)))
                .thenReturn(GatewayUnbindResult.alreadyUnbound());
        executor.executeUnbind(sub);

        // 3. RETRYABLE_ERROR -> scheduleRemoteUnbindRetryTx (reaches alert threshold 5)
        when(gateway.unbindSubscription(any(GatewayUnbindCommand.class)))
                .thenReturn(GatewayUnbindResult.retryableError("NETWORK", "timeout"));
        when(txService.scheduleRemoteUnbindRetryTx("SUB_1", 1L, 4)).thenReturn(5);
        executor.executeUnbind(sub);
        verify(txService).scheduleRemoteUnbindRetryTx("SUB_1", 1L, 4);

        // 4. Unconfigured gateway -> scheduleRetry
        when(registry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(null);
        when(subMapper.selectBySubscriptionNo("SUB_1")).thenReturn(sub);
        executor.executeUnbindAll(List.of("SUB_1"));

        // 5. Non-pending subscription ignored
        sub.setPendingRemoteUnbind(0);
        executor.executeUnbind(sub);
        assertEquals(2.0, meterRegistry.counter("verse.billing.subscription.unbind_compensation.total",
                "provider", "STRIPE", "outcome", "retry_scheduled").count());
    }

    @Test
    void fulfillmentCoordinatorPropagatesAuthoritativeExpireAtAndCleansUpOnConflict() {
        TenantPlanFulfillmentPort fulfillmentPort = mock(TenantPlanFulfillmentPort.class);
        BillingOrderTxService orderTx = mock(BillingOrderTxService.class);
        BillingRefundCoordinator refundCoordinator = mock(BillingRefundCoordinator.class);
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingSubscriptionTxService subTx = mock(BillingSubscriptionTxService.class);
        BillingRemoteUnbindExecutor unbindExecutor = mock(BillingRemoteUnbindExecutor.class);

        BillingFulfillmentCoordinator coordinator = new BillingFulfillmentCoordinator(
                fulfillmentPort, orderTx, refundCoordinator, orderMapper, subMapper, subTx, unbindExecutor);

        LocalDateTime stripePeriodEnd = LocalDateTime.of(2027, 1, 20, 10, 0);
        BillingOrderDO paidOrder = sampleOrder("BO_INIT_1", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        paidOrder.setStatus(BillingOrderStatus.PAID.name());
        TenantPlanFulfillmentResult ok = TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.FREE, TenantPlanTier.STANDARD, 2L, stripePeriodEnd);
        when(fulfillmentPort.fulfillPaidOrder(any())).thenReturn(ok);
        when(orderTx.markFulfilledTx("BO_INIT_1", 1L, 9L)).thenReturn(paidOrder);
        when(subTx.onOrderFulfilledTx(eq(paidOrder), eq(ok), eq("sub_1"), eq("cus_1"), any(), eq(stripePeriodEnd)))
                .thenReturn(List.of("SUB_OLD_1"));

        coordinator.fulfillPaidOrder(paidOrder, 9L, new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(
                "sub_1", "cus_1", LocalDateTime.of(2026, 12, 20, 10, 0), stripePeriodEnd));

        ArgumentCaptor<TenantPlanFulfillmentCommand> cmdCap = ArgumentCaptor.forClass(TenantPlanFulfillmentCommand.class);
        verify(fulfillmentPort).fulfillPaidOrder(cmdCap.capture());
        assertEquals(stripePeriodEnd, cmdCap.getValue().authoritativeExpireAt());
        verify(unbindExecutor).executeUnbindAll(List.of("SUB_OLD_1"));

        // Conflict path on AUTO_RENEW_INITIAL: binds provider sub id, marks SIGN_FAILED, triggers unbind + refund
        BillingOrderDO conflictOrder = sampleOrder("BO_INIT_2", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        conflictOrder.setStatus(BillingOrderStatus.PAID.name());
        conflictOrder.setSubscriptionNo("SUB_CONFLICT");
        BillingSubscriptionDO pendingSub = sampleSub("SUB_CONFLICT", BillingSubscriptionStatus.PENDING_SIGN, "STRIPE");
        when(fulfillmentPort.fulfillPaidOrder(any()))
                .thenReturn(TenantPlanFulfillmentResult.permanentConflict(TenantPlanTier.PREMIUM, "ALREADY_HIGHER"));
        when(orderTx.markRefundAfterFulfillConflictTx("BO_INIT_2", 1L, "ALREADY_HIGHER", 10L))
                .thenReturn(new BillingOrderTxService.FulfillConflictTxResult(conflictOrder, 88L));
        when(subMapper.selectBySubscriptionNo("SUB_CONFLICT")).thenReturn(pendingSub);
        when(subTx.markSignFailedIfPendingTx("SUB_CONFLICT", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED))
                .thenReturn(List.of("SUB_CONFLICT"));
        when(orderMapper.selectByOrderNo("BO_INIT_2")).thenReturn(conflictOrder);

        coordinator.fulfillPaidOrder(conflictOrder, 10L, new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(
                "sub_stripe_conflict", "cus_conflict", null, null));

        verify(subMapper).casBindProviderAgreement("SUB_CONFLICT", 1L, "sub_stripe_conflict", "cus_conflict");
        verify(unbindExecutor).executeUnbindAll(List.of("SUB_CONFLICT"));
        verify(refundCoordinator).executeRefundIfEnabled(88L);

        // B-06：AUTO_RENEW_CYCLE 命中永久履约冲突（如租户已降级/停用）必须终止订阅并触发 IMMEDIATE 远程解约
        BillingOrderDO cycleConflictOrder = sampleOrder("BO_CYC_CONFLICT", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        cycleConflictOrder.setStatus(BillingOrderStatus.PAID.name());
        cycleConflictOrder.setSubscriptionNo("SUB_CYC_CONFLICT");
        when(orderTx.markRefundAfterFulfillConflictTx("BO_CYC_CONFLICT", 1L, "ALREADY_HIGHER", 11L))
                .thenReturn(new BillingOrderTxService.FulfillConflictTxResult(cycleConflictOrder, 89L));
        when(subTx.terminateCycleOnPermanentConflictTx("SUB_CYC_CONFLICT",
                BillingSubscriptionCancelSource.PLAN_EXPIRED_DOWNGRADED))
                .thenReturn(List.of("SUB_CYC_CONFLICT"));
        when(orderMapper.selectByOrderNo("BO_CYC_CONFLICT")).thenReturn(cycleConflictOrder);

        coordinator.fulfillPaidOrder(cycleConflictOrder, 11L,
                BillingFulfillmentCoordinator.SubscriptionFulfillmentContext.EMPTY);

        verify(subTx).terminateCycleOnPermanentConflictTx("SUB_CYC_CONFLICT",
                BillingSubscriptionCancelSource.PLAN_EXPIRED_DOWNGRADED);
        verify(unbindExecutor).executeUnbindAll(List.of("SUB_CYC_CONFLICT"));
        verify(refundCoordinator).executeRefundIfEnabled(89L);

        // B-02：补偿恢复路径上下文缺失 Stripe providerSubscriptionId 时主动向网关回查补齐
        BillingGatewayRegistry registry = mock(BillingGatewayRegistry.class);
        RecurringPaymentGateway stripeGw = mock(RecurringPaymentGateway.class);
        when(registry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(stripeGw);
        LocalDateTime enrichedEnd = LocalDateTime.of(2027, 2, 20, 10, 0);
        when(stripeGw.queryOrder("BO_RECOVER", "cs_rec_1", "pi_rec_1"))
                .thenReturn(new com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult(
                        com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState.PAID,
                        "pi_rec_1", 3696L, "USD", LocalDateTime.of(2027, 1, 20, 10, 0), "paid",
                        "sub_rec_1", "cus_rec_1", "in_rec_1",
                        LocalDateTime.of(2027, 1, 20, 10, 0), enrichedEnd));
        BillingOrderDO recoverOrder = sampleOrder("BO_RECOVER", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        recoverOrder.setStatus(BillingOrderStatus.PAID.name());
        recoverOrder.setSubscriptionNo("SUB_REC_1");
        recoverOrder.setProviderSessionId("cs_rec_1");
        recoverOrder.setProviderTradeNo("pi_rec_1");
        when(fulfillmentPort.fulfillPaidOrder(any()))
                .thenReturn(TenantPlanFulfillmentResult.fulfilled(
                        TenantPlanTier.FREE, TenantPlanTier.STANDARD, 2L, enrichedEnd));
        when(orderTx.markFulfilledTx("BO_RECOVER", 1L, null)).thenReturn(recoverOrder);
        when(subTx.onOrderFulfilledTx(eq(recoverOrder), any(), eq("sub_rec_1"), eq("cus_rec_1"), any(), eq(enrichedEnd)))
                .thenReturn(List.of());

        BillingFulfillmentCoordinator enrichedCoordinator = new BillingFulfillmentCoordinator(
                fulfillmentPort, orderTx, refundCoordinator, orderMapper, subMapper, subTx, unbindExecutor, registry, null);
        enrichedCoordinator.fulfillPaidOrder(recoverOrder, null,
                BillingFulfillmentCoordinator.SubscriptionFulfillmentContext.EMPTY);

        verify(subTx).onOrderFulfilledTx(eq(recoverOrder), any(), eq("sub_rec_1"), eq("cus_rec_1"), any(), eq(enrichedEnd));
    }

    @Test
    void txServiceProtectsAntiZombieAlipaySignAndActivationEligibilityAndPromoConsumption() {
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingPromoUsageMapper promoMapper = mock(BillingPromoUsageMapper.class);
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingRefundMapper refundMapper = mock(BillingRefundMapper.class);
        TenantMembershipPort membership = mock(TenantMembershipPort.class);
        TenantActivityPort activityPort = mock(TenantActivityPort.class);
        BillingSubscriptionTxService tx = new BillingSubscriptionTxService(
                subMapper, promoMapper, orderMapper, refundMapper, new BillingProperties(),
                membership, activityPort, new SimpleMeterRegistry(), FIXED_CLOCK);

        // 1. Late Alipay sign after initial order expired -> SIGN_FAILED + immediate remote unbind
        BillingSubscriptionDO pending = sampleSub("SUB_ALI_1", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        pending.setInitialOrderNo("BO_ALI_1");
        BillingOrderDO expiredOrder = sampleOrder("BO_ALI_1", BillingOrderSource.AUTO_RENEW_INITIAL, "ALIPAY");
        expiredOrder.setStatus(BillingOrderStatus.EXPIRED.name());
        when(subMapper.selectBySubscriptionNo("SUB_ALI_1")).thenReturn(pending);
        when(orderMapper.selectByOrderNo("BO_ALI_1")).thenReturn(expiredOrder);
        when(membership.recipientRole(100L, 10L)).thenReturn("ADMIN");
        when(membership.findTenant(100L, true)).thenReturn(Optional.of(sampleTenantSnapshot(100L, TenantPlanTier.FREE, 1L)));

        BillingSubscriptionTxService.AlipaySignBindResult lateSign =
                tx.bindAlipayAgreementOnSignTx("SUB_ALI_1", "AGR_ZOMBIE", "20881");
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.NEEDS_IMMEDIATE_UNBIND,
                lateSign.outcome());
        assertEquals("SUB_ALI_1", lateSign.unbindSubscriptionNo());

        // 1.5 B-07：并发重复 dut_user_sign 撞上已绑定协议 ID 的 PENDING_SIGN -> ALREADY_BOUND_IN_FLIGHT，禁止二次首扣
        BillingSubscriptionDO alreadyBoundPending = sampleSub("SUB_ALI_BOUND", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        alreadyBoundPending.setProviderSubscriptionId("AGR_BOUND_1");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_ALI_BOUND")).thenReturn(alreadyBoundPending);
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.ALREADY_BOUND_IN_FLIGHT,
                tx.bindAlipayAgreementOnSignTx("SUB_ALI_BOUND", "AGR_BOUND_1", "20881").outcome());
        verify(subMapper, never()).casBindProviderAgreementFirstTime(eq("SUB_ALI_BOUND"), anyLong(), any(), any());

        // 2. Order fulfilled -> consumes 12% promo, replaces old sub, activates new sub, records activity
        BillingOrderDO fulfilledInit = sampleOrder("BO_INIT_OK", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        fulfilledInit.setSubscriptionNo("SUB_NEW");
        fulfilledInit.setDiscountCode(BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88);
        fulfilledInit.setOriginalAmountMinor(4200L);
        fulfilledInit.setAmountMinor(3696L);
        BillingSubscriptionDO subNew = sampleSub("SUB_NEW", BillingSubscriptionStatus.PENDING_SIGN, "STRIPE");
        BillingSubscriptionDO oldActive = sampleSub("SUB_OLD", BillingSubscriptionStatus.ACTIVE, "STRIPE");
        oldActive.setProviderSubscriptionId("sub_old_stripe");
        when(subMapper.selectBySubscriptionNo("SUB_NEW")).thenReturn(subNew);
        when(subMapper.selectLifecycleManagedByTenant(100L)).thenReturn(List.of(oldActive, subNew));
        when(subMapper.casTransitionToStopped(eq("SUB_OLD"), anyString(), anyLong(), eq("REPLACED"),
                any(), eq("PLAN_UPGRADED"), any(), eq(1), eq("IMMEDIATE"), any())).thenReturn(1);
        when(subMapper.casActivate(eq("SUB_NEW"), eq(1L), eq("sub_new_stripe"), eq("cus_new"),
                eq(20), any(), any(), any(), any(), any(), isNull())).thenReturn(1);

        TenantPlanFulfillmentResult fulfillRes = TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.STANDARD, TenantPlanTier.PREMIUM, 3L, LocalDateTime.of(2027, 1, 20, 10, 0));
        List<String> toUnbind = tx.onOrderFulfilledTx(fulfilledInit, fulfillRes, "sub_new_stripe", "cus_new",
                LocalDateTime.of(2026, 12, 20, 10, 0), LocalDateTime.of(2027, 1, 20, 10, 0));

        verify(promoMapper).insert(any(BillingPromoUsageDO.class));
        verify(activityPort).recordSystemPlanActivity(eq(100L), eq("sub-enabled-SUB_NEW"),
                eq(TenantActivityType.TENANT_AUTO_RENEW_ENABLED), any(), any());
        assertEquals(List.of("SUB_OLD"), toUnbind);

        // 3. Subscriber revoked mid-checkout -> activation blocked + immediate unbind queued
        when(membership.recipientRole(100L, 10L)).thenReturn("MEMBER");
        BillingSubscriptionDO subRevoked = sampleSub("SUB_REV", BillingSubscriptionStatus.PENDING_SIGN, "STRIPE");
        BillingOrderDO revokedOrder = sampleOrder("BO_REV", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        revokedOrder.setSubscriptionNo("SUB_REV");
        when(subMapper.selectBySubscriptionNo("SUB_REV")).thenReturn(subRevoked);
        when(subMapper.casTransitionToStopped(eq("SUB_REV"), eq("PENDING_SIGN"), eq(1L),
                eq("CANCELED_AT_PERIOD_END"), eq("sub_rev_stripe"), eq("SUBSCRIBER_INELIGIBLE_AT_ACTIVATION"),
                any(), eq(1), eq("IMMEDIATE"), any())).thenReturn(1);

        List<String> revokedUnbind = tx.onOrderFulfilledTx(revokedOrder, fulfillRes, "sub_rev_stripe", "cus_rev",
                null, LocalDateTime.of(2027, 1, 20, 10, 0));
        assertEquals(List.of("SUB_REV"), revokedUnbind);
        verify(subMapper, never()).casActivate(eq("SUB_REV"), anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        // 3.5 B-13：支付宝第 2 期续费基准日固定取原 nextBillingAt（而非更晚的 currentPeriodEnd），防止提前续费跨月跳月白送 1 个月
        BillingSubscriptionDO aliEarlyRenew = sampleSub("SUB_ALI_EARLY", BillingSubscriptionStatus.ACTIVE, "ALIPAY");
        aliEarlyRenew.setBillingAnchorDay(28);
        aliEarlyRenew.setCycleSeq(1);
        aliEarlyRenew.setNextBillingAt(LocalDateTime.of(2027, 1, 28, 9, 0));
        aliEarlyRenew.setCurrentPeriodEnd(LocalDateTime.of(2027, 2, 2, 10, 0));
        BillingOrderDO aliCycle2Order = sampleOrder("BO_ALI_C2", BillingOrderSource.AUTO_RENEW_CYCLE, "ALIPAY");
        aliCycle2Order.setSubscriptionNo("SUB_ALI_EARLY");
        aliCycle2Order.setCycleSeq(2);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_ALI_EARLY")).thenReturn(aliEarlyRenew);
        when(subMapper.casAdvanceCycle(eq("SUB_ALI_EARLY"), eq("ACTIVE"), eq(1L), eq(2),
                any(), any(), eq(LocalDateTime.of(2027, 2, 28, 9, 0)), any(), any(), eq(LocalDateTime.of(2027, 2, 28, 9, 0))))
                .thenReturn(1);
        tx.onOrderFulfilledTx(aliCycle2Order, TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.STANDARD, TenantPlanTier.STANDARD, 4L, LocalDateTime.of(2027, 3, 2, 10, 0)),
                null, null, null, null);
        verify(subMapper).casAdvanceCycle(eq("SUB_ALI_EARLY"), eq("ACTIVE"), eq(1L), eq(2),
                any(), any(), eq(LocalDateTime.of(2027, 2, 28, 9, 0)), any(), any(),
                eq(LocalDateTime.of(2027, 2, 28, 9, 0)));

        // 3.6 B-05：租户降级时不仅归档 CANCELED_AT_PERIOD_END，还终止残留 ACTIVE 订阅并排队 IMMEDIATE 解约
        BillingSubscriptionDO strayActive = sampleSub("SUB_STRAY", BillingSubscriptionStatus.ACTIVE, "STRIPE");
        strayActive.setProviderSubscriptionId("sub_stray_1");
        when(subMapper.selectLifecycleManagedByTenantForUpdate(100L)).thenReturn(List.of(strayActive));
        when(subMapper.casTransitionToStopped(eq("SUB_STRAY"), eq("ACTIVE"), eq(1L), eq("EXPIRED"),
                eq("sub_stray_1"), eq("PLAN_EXPIRED_DOWNGRADED"), any(), eq(1), eq("IMMEDIATE"), any()))
                .thenReturn(1);
        List<BillingSubscriptionTxService.FrozenSubscription> terminatedOnDowngrade =
                tx.terminateAllOnDowngradeInCurrentTx(100L);
        verify(subMapper).markCanceledExpiredByTenant(100L);
        assertEquals(1, terminatedOnDowngrade.size());
        assertTrue(terminatedOnDowngrade.get(0).needsRemoteUnbind());

        // 4. MANUAL RENEW during PAST_DUE replaces failed subscription
        BillingOrderDO manualRenew = sampleOrder("BO_MAN_1", BillingOrderSource.MANUAL, "ALIPAY");
        manualRenew.setOrderType(BillingOrderType.RENEW.name());
        BillingSubscriptionDO pastDueSub = sampleSub("SUB_PD", BillingSubscriptionStatus.PAST_DUE, "ALIPAY");
        pastDueSub.setProviderSubscriptionId("AGR_PD");
        when(subMapper.selectActiveByTenant(100L)).thenReturn(pastDueSub);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_PD")).thenReturn(pastDueSub);
        when(subMapper.casTransitionToStopped(eq("SUB_PD"), eq("PAST_DUE"), eq(1L), eq("REPLACED"),
                eq("AGR_PD"), eq("MANUAL_RENEW_REPLACED"), any(), eq(1), eq("IMMEDIATE"), any())).thenReturn(1);
        List<String> replacedPastDue = tx.onOrderFulfilledTx(manualRenew, fulfillRes, null, null, null, null);
        assertEquals(List.of("SUB_PD"), replacedPastDue);
    }

    @Test
    void txServiceEnforcesStripeMoneyMismatchManualCollisionAndGraceFailureIdempotency() {
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingPromoUsageMapper promoMapper = mock(BillingPromoUsageMapper.class);
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingRefundMapper refundMapper = mock(BillingRefundMapper.class);
        TenantMembershipPort membership = mock(TenantMembershipPort.class);
        TenantActivityPort activityPort = mock(TenantActivityPort.class);
        BillingSubscriptionTxService tx = new BillingSubscriptionTxService(
                subMapper, promoMapper, orderMapper, refundMapper, new BillingProperties(),
                membership, activityPort, new SimpleMeterRegistry(), FIXED_CLOCK);

        BillingSubscriptionDO stripeSub = sampleSub("SUB_STR_1", BillingSubscriptionStatus.ACTIVE, "STRIPE");
        stripeSub.setCurrency("USD");
        stripeSub.setRecurringAmountMinor(4200L);
        stripeSub.setProviderSubscriptionId("sub_stripe_1");
        when(subMapper.selectByProviderSubscriptionId("STRIPE", "sub_stripe_1")).thenReturn(stripeSub);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_STR_1")).thenReturn(stripeSub);
        when(membership.findTenant(100L, false)).thenReturn(Optional.of(
                sampleTenantSnapshot(100L, TenantPlanTier.STANDARD, 2L)));

        // 1. Stripe amount mismatch -> REFUND_REQUIRED + manual refund record; clientRequestId 绑定不可变 invoiceId（B-04）
        BillingSubscriptionTxService.StripeCycleOrderResult mismatch = tx.recordStripeCyclePaidOrderTx(
                null, "sub_stripe_1", "in_bad_amt", "pi_bad", 9999L, "USD",
                LocalDateTime.of(2026, 12, 20, 10, 0));
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.IGNORED, mismatch.outcome());
        ArgumentCaptor<BillingOrderDO> orderInsertCap = ArgumentCaptor.forClass(BillingOrderDO.class);
        verify(orderMapper).insert(orderInsertCap.capture());
        assertEquals("cyc-st-in_bad_amt", orderInsertCap.getValue().getClientRequestId());
        verify(refundMapper).insert(any(BillingRefundDO.class));

        // 1.5 B-03：已停用订阅（CANCELED_AT_PERIOD_END）收到 Stripe 迟到扣款 -> 落库 REFUNDING 订单 + 退款单 + 排队立即解约
        BillingSubscriptionDO stoppedSub = sampleSub("SUB_STOPPED", BillingSubscriptionStatus.CANCELED_AT_PERIOD_END, "STRIPE");
        stoppedSub.setProviderSubscriptionId("sub_stopped_1");
        when(subMapper.selectByProviderSubscriptionId("STRIPE", "sub_stopped_1")).thenReturn(stoppedSub);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_STOPPED")).thenReturn(stoppedSub);
        when(refundMapper.insert(any(BillingRefundDO.class))).thenAnswer(inv -> {
            BillingRefundDO r = inv.getArgument(0);
            r.setId(901L);
            return 1;
        });
        BillingSubscriptionTxService.StripeCycleOrderResult stoppedRes = tx.recordStripeCyclePaidOrderTx(
                null, "sub_stopped_1", "in_late_stopped", "pi_late_stopped", 4200L, "USD",
                LocalDateTime.of(2026, 12, 20, 10, 0));
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.STOPPED_NEEDS_UNBIND,
                stoppedRes.outcome());
        assertEquals(901L, stoppedRes.refundId());
        assertEquals("SUB_STOPPED", stoppedRes.unbindSubscriptionNo());
        verify(subMapper).casEnqueueRemoteUnbind(eq("SUB_STOPPED"), eq(1L), eq("sub_stopped_1"), any());

        // 2. Alipay cycle order colliding with in-flight MANUAL order -> CONFLICT_MANUAL_ACTIVE (+5m, no failure)
        BillingSubscriptionDO aliSub = sampleSub("SUB_ALI_2", BillingSubscriptionStatus.ACTIVE, "ALIPAY");
        BillingOrderDO activeManual = sampleOrder("BO_MAN_INFLIGHT", BillingOrderSource.MANUAL, "ALIPAY");
        when(orderMapper.insert(any(BillingOrderDO.class))).thenThrow(new DuplicateKeyException("uk_active_tenant"));
        when(orderMapper.selectActiveByTenant(100L)).thenReturn(activeManual);
        BillingSubscriptionTxService.AlipayCycleInitResult collision =
                tx.createAlipayCycleInitOrderTx(aliSub, 2, 1);
        assertEquals(BillingSubscriptionTxService.AlipayCycleInitResult.Outcome.CONFLICT_MANUAL_ACTIVE,
                collision.outcome());
        verify(subMapper).casRescheduleRetry(eq("SUB_ALI_2"), eq("ACTIVE"), eq(1L), eq(0),
                eq(LocalDateTime.of(2026, 12, 20, 10, 5)));

        // 3. First payment failure enters PAST_DUE; duplicate Stripe webhook on same invoice returns replayIdempotentSync=true（I-03）
        when(subMapper.casMarkPastDue(eq("SUB_STR_1"), eq(1L), eq("in_fail_1"), any(), any())).thenReturn(1);
        BillingSubscriptionDO pastDueAfter = sampleSub("SUB_STR_1", BillingSubscriptionStatus.PAST_DUE, "STRIPE");
        pastDueAfter.setProviderLatestInvoiceId("in_fail_1");
        pastDueAfter.setRenewalAttemptCount(1);
        pastDueAfter.setGraceUntil(LocalDateTime.of(2026, 12, 23, 10, 0));
        when(subMapper.selectBySubscriptionNo("SUB_STR_1")).thenReturn(pastDueAfter);

        BillingSubscriptionTxService.FailureTransitionResult firstFail = tx.recordPaymentFailureTx(
                PaymentProviderType.STRIPE, null, "sub_stripe_1", "in_fail_1", "card_declined", "declined", true);
        assertTrue(firstFail.shouldAlert());
        assertTrue(firstFail.shouldSyncTenantGrace());
        assertFalse(firstFail.graceExhausted());

        when(subMapper.selectByProviderSubscriptionId("STRIPE", "sub_stripe_1")).thenReturn(pastDueAfter);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_STR_1")).thenReturn(pastDueAfter);
        BillingSubscriptionTxService.FailureTransitionResult dupFail = tx.recordPaymentFailureTx(
                PaymentProviderType.STRIPE, null, "sub_stripe_1", "in_fail_1", "card_declined", "declined", true);
        assertFalse(dupFail.shouldAlert());
        assertTrue(dupFail.shouldSyncTenantGrace());
        assertTrue(dupFail.replayIdempotentSync());
        assertEquals(pastDueAfter.getGraceUntil(), dupFail.graceUntil());
        verify(subMapper, org.mockito.Mockito.times(1))
                .casMarkPastDue(eq("SUB_STR_1"), eq(1L), eq("in_fail_1"), any(), any());
    }

    private static TenantAccessPort.TenantSnapshot sampleTenantSnapshot(Long tenantId, TenantPlanTier tier, Long ver) {
        return new TenantAccessPort.TenantSnapshot(
                tenantId, "团队", "TEAM", tier, ver, 10L, 1, 600, 1000000, 1, 1, 1);
    }

    private static BillingSubscriptionDO sampleSub(String subNo, BillingSubscriptionStatus status, String provider) {
        BillingSubscriptionDO sub = new BillingSubscriptionDO();
        sub.setId(1L);
        sub.setSubscriptionNo(subNo);
        sub.setTenantId(100L);
        sub.setSubscriberUserId(10L);
        sub.setPlanTier("STANDARD");
        sub.setBillingCycle("MONTHLY");
        sub.setProvider(provider);
        sub.setCurrency("STRIPE".equals(provider) ? "USD" : "CNY");
        sub.setRecurringAmountMinor("STRIPE".equals(provider) ? 4200L : 29900L);
        sub.setStatus(status.name());
        sub.setCycleSeq(1);
        sub.setBillingAnchorDay(20);
        sub.setRenewalAttemptCount(0);
        sub.setVersion(1L);
        return sub;
    }

    private static BillingOrderDO sampleOrder(String orderNo, BillingOrderSource source, String provider) {
        BillingOrderDO order = new BillingOrderDO();
        order.setOrderNo(orderNo);
        order.setTenantId(100L);
        order.setOperatorId(10L);
        order.setOrderType(BillingOrderType.UPGRADE.name());
        order.setOrderSource(source.name());
        order.setTargetPlanTier("STANDARD");
        order.setBillingCycle("MONTHLY");
        order.setProvider(provider);
        order.setCurrency("STRIPE".equals(provider) ? "USD" : "CNY");
        order.setAmountMinor("STRIPE".equals(provider) ? 3696L : 26312L);
        order.setStatus(BillingOrderStatus.PENDING.name());
        order.setVersion(1L);
        return order;
    }
}
