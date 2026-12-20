package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingCycle;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingRemoteUnbindMode;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingPromoUsageDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingPromoUsageMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingWebhookEventMapper;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCancelReqDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCurrentRespDTO;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

class BillingSubscriptionServiceAndTxTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-02-01T02:00:00Z"), ZoneId.of("Asia/Shanghai"));

    @Test
    void orderTxServiceEnforcesAutoRenewGuards88PercentEligibilityAndConflictCodes() {
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingWebhookEventMapper webhookMapper = mock(BillingWebhookEventMapper.class);
        BillingRefundMapper refundMapper = mock(BillingRefundMapper.class);
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingPromoUsageMapper promoMapper = mock(BillingPromoUsageMapper.class);
        TenantPlanFulfillmentPort fulfillmentPort = mock(TenantPlanFulfillmentPort.class);
        UserDirectoryPort userDirectory = mock(UserDirectoryPort.class);
        BillingProperties props = new BillingProperties();

        BillingOrderTxService txService = new BillingOrderTxService(
                tenantAccess, orderMapper, webhookMapper, refundMapper, props, new SimpleMeterRegistry(),
                subMapper, promoMapper, fulfillmentPort, userDirectory);

        UserContext actor = new UserContext().setUserId(10L).setCurrentTenantId(100L).setRole("SUPER_ADMIN");
        TenantAccessPort.TenantSnapshot standardTeam = new TenantAccessPort.TenantSnapshot(
                100L, "TeamA", "TEAM", TenantPlanTier.STANDARD, 2L, 10L, 1, 60, 60000, 1, 1, 1);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(standardTeam);
        when(tenantAccess.lockActiveTenantForShare(100L)).thenReturn(standardTeam);
        when(userDirectory.lockActiveUserForShare(10L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserProfileView(10L, "alice", "Alice", null, 1, 0, 100L)));

        // 1. 年付不允许开启自动续费 -> A002209
        ClientException yearlyEx = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.PREMIUM, BillingCycle.YEARLY,
                PaymentProviderType.STRIPE, BillingCurrency.USD, 2L, "req-yearly-1", true));
        assertEquals(BillingErrorCodeEnum.BILLING_AUTO_RENEW_CYCLE_UNSUPPORTED.code(), yearlyEx.getErrorCode());

        // 2. 同档已有 ACTIVE 订阅 -> A002211
        BillingSubscriptionDO activeStd = new BillingSubscriptionDO();
        activeStd.setSubscriptionNo("SUB_OLD");
        activeStd.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        activeStd.setPlanTier(TenantPlanTier.STANDARD.name());
        when(subMapper.selectActiveByTenant(100L)).thenReturn(activeStd);
        ClientException dupSubEx = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.RENEW, TenantPlanTier.STANDARD, BillingCycle.MONTHLY,
                PaymentProviderType.STRIPE, BillingCurrency.USD, 2L, "req-dup-sub-1", true));
        assertEquals(BillingErrorCodeEnum.BILLING_SUBSCRIPTION_ALREADY_ACTIVE.code(), dupSubEx.getErrorCode());

        // 3. ACTIVE 自动续费期间禁止手工单次续费（月付和年付均拒绝 -> A002213）
        ClientException manualYearlyEx = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.RENEW, TenantPlanTier.STANDARD, BillingCycle.YEARLY,
                PaymentProviderType.STRIPE, BillingCurrency.USD, 2L, "req-man-yr-1", false));
        assertEquals(BillingErrorCodeEnum.BILLING_MANUAL_RENEW_BLOCKED_BY_AUTO_RENEW.code(),
                manualYearlyEx.getErrorCode());

        // 4. 单次付费剩余 > 7 天发起 RENEW + autoRenew -> A002216
        when(subMapper.selectActiveByTenant(100L)).thenReturn(null);
        when(fulfillmentPort.findPlanExpireAt(100L)).thenReturn(LocalDateTime.now().plusDays(15));
        ClientException earlyEx = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.RENEW, TenantPlanTier.STANDARD, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 2L, "req-early-1", true));
        assertEquals(BillingErrorCodeEnum.BILLING_AUTO_RENEW_RENEW_TOO_EARLY.code(), earlyEx.getErrorCode());

        // 5. 首次尊享版自动续费享 88 折（CNY 99900 -> 87912）且创建 PENDING_SIGN 订阅
        when(promoMapper.countByTenantTierPromo(100L, "PREMIUM",
                BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88)).thenReturn(0);
        when(subMapper.selectLatestCustomerIdByTenantAndSubscriber(100L, 10L, "ALIPAY")).thenReturn(null);
        BillingOrderTxService.CreateInitResult discountedRes = txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.PREMIUM, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 2L, "req-prem-88", true);
        assertTrue(discountedRes.newlyCreated());
        assertEquals(87912L, discountedRes.order().getAmountMinor());
        assertEquals(99900L, discountedRes.order().getOriginalAmountMinor());
        assertEquals(BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88, discountedRes.order().getDiscountCode());
        assertEquals(BillingOrderSource.AUTO_RENEW_INITIAL.name(), discountedRes.order().getOrderSource());
        assertNotNull(discountedRes.subscription());
        assertEquals(BillingSubscriptionStatus.PENDING_SIGN.name(), discountedRes.subscription().getStatus());

        // 6. 已核销过的同档重开自动续费恢复原价 99900
        when(promoMapper.countByTenantTierPromo(100L, "PREMIUM",
                BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88)).thenReturn(1);
        BillingOrderTxService.CreateInitResult fullPriceRes = txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.PREMIUM, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 2L, "req-prem-full", true);
        assertEquals(99900L, fullPriceRes.order().getAmountMinor());
        assertNull(fullPriceRes.order().getDiscountCode());

        // 7. 幂等键碰撞但 orderSource 不一致 -> A002207
        BillingOrderDO existingManual = new BillingOrderDO();
        existingManual.setOrderType("UPGRADE");
        existingManual.setOrderSource("MANUAL");
        existingManual.setTargetPlanTier("PREMIUM");
        existingManual.setBillingCycle("MONTHLY");
        existingManual.setProvider("ALIPAY");
        existingManual.setExpectedPlanVersion(2L);
        when(orderMapper.selectByTenantAndClientRequestId(100L, "req-mismatch")).thenReturn(existingManual);
        ClientException idemEx = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.PREMIUM, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 2L, "req-mismatch", true));
        assertEquals(BillingErrorCodeEnum.BILLING_IDEMPOTENCY_CONFLICT.code(), idemEx.getErrorCode());

        // 8. uk_active_tenant 与在途 AUTO_RENEW_CYCLE 碰撞 -> A002215
        when(orderMapper.selectByTenantAndClientRequestId(100L, "req-cyc-collision")).thenReturn(null);
        when(orderMapper.insert(any(BillingOrderDO.class))).thenThrow(new DuplicateKeyException("uk_active_tenant"));
        BillingOrderDO activeCycle = new BillingOrderDO();
        activeCycle.setOrderSource(BillingOrderSource.AUTO_RENEW_CYCLE.name());
        when(orderMapper.selectActiveByTenant(100L)).thenReturn(activeCycle);
        ClientException cycColEx = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.PREMIUM, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 2L, "req-cyc-collision", false));
        assertEquals(BillingErrorCodeEnum.BILLING_AUTO_RENEW_IN_PROGRESS.code(), cycColEx.getErrorCode());
    }

    @Test
    void subscriptionTxServiceHandlesFulfillmentPromoActivationAndPortalReactivation() {
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingPromoUsageMapper promoMapper = mock(BillingPromoUsageMapper.class);
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingRefundMapper refundMapper = mock(BillingRefundMapper.class);
        TenantMembershipPort membership = mock(TenantMembershipPort.class);
        TenantActivityPort activity = mock(TenantActivityPort.class);
        BillingSubscriptionTxService txService = new BillingSubscriptionTxService(
                subMapper, promoMapper, orderMapper, refundMapper, new BillingProperties(),
                membership, activity, new SimpleMeterRegistry(), FIXED_CLOCK);

        // 1. AUTO_RENEW_INITIAL FULFILLED：写入 t_billing_promo_usage，替换旧订阅，激活新订阅
        BillingOrderDO initOrder = new BillingOrderDO();
        initOrder.setOrderNo("BO_INIT_1");
        initOrder.setTenantId(100L);
        initOrder.setOrderSource(BillingOrderSource.AUTO_RENEW_INITIAL.name());
        initOrder.setSubscriptionNo("SUB_NEW");
        initOrder.setTargetPlanTier("PREMIUM");
        initOrder.setAmountMinor(87912L);
        initOrder.setOriginalAmountMinor(99900L);
        initOrder.setDiscountCode(BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88);

        BillingSubscriptionDO newSub = new BillingSubscriptionDO();
        newSub.setSubscriptionNo("SUB_NEW");
        newSub.setTenantId(100L);
        newSub.setSubscriberUserId(10L);
        newSub.setProvider("STRIPE");
        newSub.setPlanTier("PREMIUM");
        newSub.setStatus(BillingSubscriptionStatus.PENDING_SIGN.name());
        newSub.setVersion(1L);

        BillingSubscriptionDO oldSub = new BillingSubscriptionDO();
        oldSub.setSubscriptionNo("SUB_OLD");
        oldSub.setTenantId(100L);
        oldSub.setProvider("STRIPE");
        oldSub.setProviderSubscriptionId("sub_old_stripe");
        oldSub.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        oldSub.setVersion(2L);

        when(subMapper.selectBySubscriptionNo("SUB_NEW")).thenReturn(newSub);
        when(membership.recipientRole(100L, 10L)).thenReturn("ADMIN");
        when(subMapper.selectLifecycleManagedByTenant(100L)).thenReturn(List.of(oldSub, newSub));
        when(subMapper.casTransitionToStopped(eq("SUB_OLD"), eq("ACTIVE"), eq(2L), eq("REPLACED"),
                any(), eq("PLAN_UPGRADED"), any(), eq(1), eq("IMMEDIATE"), any())).thenReturn(1);
        when(subMapper.casActivate(eq("SUB_NEW"), eq(1L), eq("sub_new_stripe"), eq("cus_1"),
                eq(1), any(), any(), any(), any(), any(), isNull())).thenReturn(1);

        TenantPlanFulfillmentResult fulfillRes = TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.STANDARD, TenantPlanTier.PREMIUM, 3L, LocalDateTime.of(2026, 3, 1, 10, 0));
        List<String> toUnbind = txService.onOrderFulfilledTx(initOrder, fulfillRes, "sub_new_stripe", "cus_1",
                LocalDateTime.of(2026, 2, 1, 10, 0), LocalDateTime.of(2026, 3, 1, 10, 0));
        assertEquals(List.of("SUB_OLD"), toUnbind);
        ArgumentCaptor<BillingPromoUsageDO> promoCaptor = ArgumentCaptor.forClass(BillingPromoUsageDO.class);
        verify(promoMapper).insert(promoCaptor.capture());
        assertEquals(11988L, promoCaptor.getValue().getDiscountMinor());
        // I-02：校验系统动态 details 键名与 TenantActivityType 白名单一致（plan / planExpireAt）
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Map<String, Object>> actDetailsCap = ArgumentCaptor.forClass(java.util.Map.class);
        verify(activity).recordSystemPlanActivity(eq(100L), eq("sub-enabled-SUB_NEW"), any(), any(), actDetailsCap.capture());
        assertEquals("PREMIUM", actDetailsCap.getValue().get("plan"));
        assertNotNull(actDetailsCap.getValue().get("planExpireAt"));
        assertFalse(actDetailsCap.getValue().containsKey("planTier"));

        // B-02：Stripe 首单激活缺失 providerSubscriptionId 必须抛 ServerException 触发回滚，绝不落成僵尸 ACTIVE
        BillingSubscriptionDO missingStripeIdSub = new BillingSubscriptionDO();
        missingStripeIdSub.setSubscriptionNo("SUB_NO_STRIPE_ID");
        missingStripeIdSub.setTenantId(100L);
        missingStripeIdSub.setSubscriberUserId(10L);
        missingStripeIdSub.setProvider("STRIPE");
        missingStripeIdSub.setPlanTier("PREMIUM");
        missingStripeIdSub.setStatus(BillingSubscriptionStatus.PENDING_SIGN.name());
        missingStripeIdSub.setVersion(1L);
        BillingOrderDO missingIdOrder = new BillingOrderDO();
        missingIdOrder.setOrderNo("BO_INIT_MISS");
        missingIdOrder.setTenantId(100L);
        missingIdOrder.setOrderSource(BillingOrderSource.AUTO_RENEW_INITIAL.name());
        missingIdOrder.setSubscriptionNo("SUB_NO_STRIPE_ID");
        missingIdOrder.setTargetPlanTier("PREMIUM");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_NO_STRIPE_ID")).thenReturn(missingStripeIdSub);
        assertThrows(com.yonagi.verse.common.convention.exception.ServerException.class,
                () -> txService.onOrderFulfilledTx(missingIdOrder, fulfillRes, null, "cus_1",
                        LocalDateTime.of(2026, 2, 1, 10, 0), LocalDateTime.of(2026, 3, 1, 10, 0)));

        // B-03：平台解绑严禁直接关闭 PENDING_SIGN（必须通过取消待支付订单处理）
        when(subMapper.selectBySubscriptionNoAndTenantForUpdate("SUB_NO_STRIPE_ID", 100L))
                .thenReturn(missingStripeIdSub);
        ClientException pendingCancelEx = assertThrows(ClientException.class,
                () -> txService.cancelByPlatformAdminTx(100L, "SUB_NO_STRIPE_ID"));
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_STATE_INVALID.code(), pendingCancelEx.getErrorCode());

        // 2. B-12：Portal 乱序旧事件（cancelAtPeriodEndReverted=false）不误触发反制重取消；
        //    确认撤销取消（previous_attributes.cancel_at_period_end=true->false）立即反制重取消
        BillingSubscriptionDO canceled = new BillingSubscriptionDO();
        canceled.setSubscriptionNo("SUB_CANCELED");
        canceled.setProvider("STRIPE");
        canceled.setProviderSubscriptionId("sub_c1");
        canceled.setStatus(BillingSubscriptionStatus.CANCELED_AT_PERIOD_END.name());
        canceled.setVersion(3L);
        when(subMapper.selectBySubscriptionNo("SUB_CANCELED")).thenReturn(canceled);

        BillingSubscriptionTxService.ProviderSyncResult oooRes = txService.handleProviderSubscriptionSyncTx(
                PaymentProviderType.STRIPE, "SUB_CANCELED", "sub_c1", false, false, Boolean.FALSE);
        assertEquals(BillingSubscriptionTxService.ProviderSyncResult.Outcome.NOOP, oooRes.outcome());
        verify(subMapper, never()).casEnqueueRemoteUnbind(eq("SUB_CANCELED"), anyLong(), anyString(), any());

        BillingSubscriptionTxService.ProviderSyncResult syncRes = txService.handleProviderSubscriptionSyncTx(
                PaymentProviderType.STRIPE, "SUB_CANCELED", "sub_c1", false, false, Boolean.TRUE);
        assertEquals(BillingSubscriptionTxService.ProviderSyncResult.Outcome.FORCE_IMMEDIATE_UNBIND,
                syncRes.outcome());
        verify(subMapper).casEnqueueRemoteUnbind(eq("SUB_CANCELED"), eq(3L), eq("sub_c1"), any());

        // 3. I-03：Stripe 重复 invoice.payment_failed 同发票不重置宽限期/不增次，但允许幂等补齐下游副作用
        BillingSubscriptionDO pastDue = new BillingSubscriptionDO();
        pastDue.setSubscriptionNo("SUB_PD");
        pastDue.setStatus(BillingSubscriptionStatus.PAST_DUE.name());
        pastDue.setProviderLatestInvoiceId("in_fail_1");
        pastDue.setCycleSeq(1);
        pastDue.setRenewalAttemptCount(1);
        pastDue.setGraceUntil(LocalDateTime.of(2026, 2, 4, 10, 0));
        pastDue.setVersion(4L);
        when(subMapper.selectBySubscriptionNo("SUB_PD")).thenReturn(pastDue);
        BillingSubscriptionTxService.FailureTransitionResult dupFail = txService.recordPaymentFailureTx(
                PaymentProviderType.STRIPE, "SUB_PD", "sub_pd", "in_fail_1", "card_declined", "declined", true);
        assertFalse(dupFail.shouldAlert());
        assertTrue(dupFail.replayIdempotentSync());
        verify(subMapper, never()).casClaimPastDueRetry(anyString(), anyLong(), anyInt(), any());
    }

    @Test
    void subscriptionServiceRestrictsStripePortalToOriginalSubscriberOnly() {
        BillingProperties props = new BillingProperties();
        props.setReturnBaseUrl("https://app.example.com");
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingPromoUsageMapper promoMapper = mock(BillingPromoUsageMapper.class);
        BillingSubscriptionTxService txService = mock(BillingSubscriptionTxService.class);
        BillingRemoteUnbindExecutor unbindExecutor = mock(BillingRemoteUnbindExecutor.class);
        BillingGatewayRegistry registry = mock(BillingGatewayRegistry.class);
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
        TenantPlanFulfillmentPort fulfillmentPort = mock(TenantPlanFulfillmentPort.class);
        UserDirectoryPort userDirectory = mock(UserDirectoryPort.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.increment(anyString())).thenReturn(1L);
        when(valueOps.setIfAbsent(anyString(), anyString(), any())).thenReturn(true);

        BillingSubscriptionService service = new BillingSubscriptionService(
                props, subMapper, promoMapper, txService, unbindExecutor, registry,
                tenantAccess, fulfillmentPort, userDirectory, redis);

        TenantAccessPort.TenantSnapshot team = new TenantAccessPort.TenantSnapshot(
                100L, "TeamA", "TEAM", TenantPlanTier.STANDARD, 1L, 10L, 1, 60, 60000, 1, 1, 1);
        UserContext subscriber = new UserContext().setUserId(10L).setCurrentTenantId(100L).setRole("SUPER_ADMIN");
        UserContext otherAdmin = new UserContext().setUserId(20L).setCurrentTenantId(100L).setRole("ADMIN");
        when(tenantAccess.requireContext(any(), eq(100L))).thenReturn(team);

        BillingSubscriptionDO stripeSub = new BillingSubscriptionDO();
        stripeSub.setSubscriptionNo("SUB_S1");
        stripeSub.setTenantId(100L);
        stripeSub.setSubscriberUserId(10L);
        stripeSub.setProvider("STRIPE");
        stripeSub.setCurrency("USD");
        stripeSub.setPlanTier("STANDARD");
        stripeSub.setRecurringAmountMinor(4200L);
        stripeSub.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        stripeSub.setProviderCustomerId("cus_10");
        when(subMapper.selectActiveByTenant(100L)).thenReturn(stripeSub);
        when(promoMapper.selectUsedTiersByTenantAndPromo(eq(100L), anyString())).thenReturn(List.of("STANDARD"));
        when(userDirectory.findActiveUser(10L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserProfileView(10L, "alice", "Alice", null, 1, 0, 100L)));

        // 原签约人可见 Portal 按钮，另一管理员不可见且直接调用 portal-session 被 A002214 拒绝
        BillingSubscriptionCurrentRespDTO ownerView = service.getCurrentSubscription(subscriber);
        assertTrue(ownerView.getCanOpenPortal());
        assertTrue(ownerView.getCanCancel());
        assertFalse(ownerView.getFirstMonthDiscountEligibility().get("STANDARD").getEligible());
        assertTrue(ownerView.getFirstMonthDiscountEligibility().get("PREMIUM").getEligible());

        // B-03：PENDING_SIGN 不可直接调用解绑接口（canCancel 必须为 false）
        BillingSubscriptionDO pendingSub = new BillingSubscriptionDO();
        pendingSub.setSubscriptionNo("SUB_PEND");
        pendingSub.setTenantId(100L);
        pendingSub.setSubscriberUserId(10L);
        pendingSub.setProvider("ALIPAY");
        pendingSub.setCurrency("CNY");
        pendingSub.setPlanTier("STANDARD");
        pendingSub.setRecurringAmountMinor(29900L);
        pendingSub.setStatus(BillingSubscriptionStatus.PENDING_SIGN.name());
        when(subMapper.selectActiveByTenant(100L)).thenReturn(null);
        when(subMapper.selectLatestVisibleByTenant(100L)).thenReturn(pendingSub);
        assertFalse(service.getCurrentSubscription(subscriber).getCanCancel());
        when(subMapper.selectActiveByTenant(100L)).thenReturn(stripeSub);

        BillingSubscriptionCurrentRespDTO otherView = service.getCurrentSubscription(otherAdmin);
        assertFalse(otherView.getCanOpenPortal());
        assertTrue(otherView.getCanCancel());

        ClientException portalDenied = assertThrows(ClientException.class,
                () -> service.createPortalSession(otherAdmin));
        assertEquals(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED.code(), portalDenied.getErrorCode());

        RecurringPaymentGateway stripeGateway = mock(RecurringPaymentGateway.class);
        when(registry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(stripeGateway);
        when(stripeGateway.supportsCustomerPortal()).thenReturn(true);
        when(stripeGateway.createCustomerPortalUrl("cus_10", "https://app.example.com/tenants"))
                .thenReturn("https://billing.stripe.com/session/1");
        assertEquals("https://billing.stripe.com/session/1",
                service.createPortalSession(subscriber).getPortalUrl());

        // 任意管理员可在平台关闭 PAST_DUE 订阅并清空租户宽限期 + 执行远程解绑
        when(txService.cancelByPlatformAdminTx(100L, "SUB_S1"))
                .thenReturn(new BillingSubscriptionTxService.CancelResult(stripeSub, true, true, true));
        BillingSubscriptionCancelReqDTO cancelReq = new BillingSubscriptionCancelReqDTO();
        cancelReq.setSubscriptionNo("SUB_S1");
        service.cancelSubscription(otherAdmin, cancelReq);
        verify(fulfillmentPort).updatePlanGraceUntil(100L, null);
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_S1");
    }
}
