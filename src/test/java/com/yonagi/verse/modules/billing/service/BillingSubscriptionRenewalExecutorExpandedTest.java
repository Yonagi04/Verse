package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayAgreementQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayInvoiceQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionWebhookData;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 补齐 {@link BillingSubscriptionRenewalExecutor} 全量路径：首扣、Stripe Webhook、宽限期重试、支付宝代扣与签约对账。
 */
class BillingSubscriptionRenewalExecutorExpandedTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    // 2026-12-20 10:00 Asia/Shanghai（白天窗口）
    private static final Clock DAY_CLOCK = Clock.fixed(Instant.parse("2026-12-20T02:00:00Z"), SHANGHAI);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 20, 10, 0);

    private BillingProperties properties;
    private BillingGatewayRegistry registry;
    private BillingSubscriptionMapper subMapper;
    private BillingOrderMapper orderMapper;
    private BillingOrderTxService orderTx;
    private BillingSubscriptionTxService subTx;
    private BillingFulfillmentCoordinator fulfillmentCoordinator;
    private BillingRefundCoordinator refundCoordinator;
    private BillingRemoteUnbindExecutor unbindExecutor;
    private BillingSubscriptionNoticeService noticeService;
    private TenantMembershipPort membership;
    private TenantPlanFulfillmentPort fulfillmentPort;
    private SimpleMeterRegistry meterRegistry;
    private RecurringPaymentGateway stripeGw;
    private RecurringPaymentGateway alipayGw;
    private BillingSubscriptionRenewalExecutor executor;

    @BeforeEach
    void setUp() {
        properties = new BillingProperties();
        properties.setNotifyBaseUrl("https://api.verse.example");
        registry = mock(BillingGatewayRegistry.class);
        subMapper = mock(BillingSubscriptionMapper.class);
        orderMapper = mock(BillingOrderMapper.class);
        orderTx = mock(BillingOrderTxService.class);
        subTx = mock(BillingSubscriptionTxService.class);
        fulfillmentCoordinator = mock(BillingFulfillmentCoordinator.class);
        refundCoordinator = mock(BillingRefundCoordinator.class);
        unbindExecutor = mock(BillingRemoteUnbindExecutor.class);
        noticeService = mock(BillingSubscriptionNoticeService.class);
        membership = mock(TenantMembershipPort.class);
        fulfillmentPort = mock(TenantPlanFulfillmentPort.class);
        meterRegistry = new SimpleMeterRegistry();
        stripeGw = mock(RecurringPaymentGateway.class);
        alipayGw = mock(RecurringPaymentGateway.class);
        when(registry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(stripeGw);
        when(registry.findRecurringSettlementGateway(PaymentProviderType.ALIPAY)).thenReturn(alipayGw);
        when(membership.findTenant(100L, true)).thenReturn(Optional.of(tenantSnap(100L, TenantPlanTier.STANDARD)));
        when(membership.recipientRole(100L, 10L)).thenReturn("ADMIN");
        executor = new BillingSubscriptionRenewalExecutor(
                properties, registry, subMapper, orderMapper, orderTx, subTx,
                fulfillmentCoordinator, refundCoordinator, unbindExecutor, noticeService,
                membership, fulfillmentPort, meterRegistry, DAY_CLOCK);
    }

    @Test
    void constructorsAndAlipayInitialChargeAndStripeWebhooksCoverAllOutcomes() {
        BillingSubscriptionRenewalExecutor prod = new BillingSubscriptionRenewalExecutor(
                properties, registry, subMapper, orderMapper, orderTx, subTx,
                fulfillmentCoordinator, refundCoordinator, unbindExecutor, noticeService,
                membership, fulfillmentPort, meterRegistry);
        BillingSubscriptionRenewalExecutor nullClock = new BillingSubscriptionRenewalExecutor(
                properties, registry, subMapper, orderMapper, orderTx, subTx,
                fulfillmentCoordinator, refundCoordinator, unbindExecutor, noticeService,
                membership, fulfillmentPort, meterRegistry, null);
        assertNotNull(prod);
        assertNotNull(nullClock);

        // 1. Alipay 首扣：NEEDS_IMMEDIATE_UNBIND / IGNORED / 网关未配置
        when(subTx.bindAlipayAgreementOnSignTx("SUB_U", "AGR_U", "2088"))
                .thenReturn(BillingSubscriptionTxService.AlipaySignBindResult.needsImmediateUnbind("SUB_U"));
        executor.handleAlipaySignedAndInitialCharge("SUB_U", "AGR_U", "2088");
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_U");

        when(subTx.bindAlipayAgreementOnSignTx("SUB_IG", "AGR_IG", "2088"))
                .thenReturn(BillingSubscriptionTxService.AlipaySignBindResult.ignored());
        executor.handleAlipaySignedAndInitialCharge("SUB_IG", "AGR_IG", "2088");

        BillingSubscriptionDO aliSub = sub("SUB_ALI", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        aliSub.setProviderSubscriptionId("AGR_1");
        BillingOrderDO initOrder = order("BO_INIT", BillingOrderSource.AUTO_RENEW_INITIAL, "ALIPAY");
        initOrder.setDiscountCode(BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88);
        when(subTx.bindAlipayAgreementOnSignTx("SUB_ALI", "AGR_1", "2088"))
                .thenReturn(BillingSubscriptionTxService.AlipaySignBindResult.readyForInitialCharge(aliSub, initOrder));

        when(registry.findRecurringSettlementGateway(PaymentProviderType.ALIPAY)).thenReturn(null);
        executor.handleAlipaySignedAndInitialCharge("SUB_ALI", "AGR_1", "2088");
        when(registry.findRecurringSettlementGateway(PaymentProviderType.ALIPAY)).thenReturn(alipayGw);

        // 首扣 PAID -> settleOrderFromCharge（分别覆及 READY_FOR_FULFILLMENT 与 REFUND_ENQUEUED + unbind）
        when(alipayGw.chargeRecurring(any())).thenReturn(
                GatewayRecurringChargeResult.paid("tr_1", null, 26312L, "CNY", NOW, null, null));
        when(orderTx.applySyncPaidTx(eq("BO_INIT"), eq(PaymentProviderType.ALIPAY), any()))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT, initOrder, null, null));
        executor.handleAlipaySignedAndInitialCharge("SUB_ALI", "AGR_1", "2088");
        verify(fulfillmentCoordinator).fulfillPaidOrder(eq(initOrder), isNull(), any());

        when(orderTx.applySyncPaidTx(eq("BO_INIT"), eq(PaymentProviderType.ALIPAY), any()))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED, initOrder, 77L, "LATE", "SUB_ALI"));
        executor.handleAlipaySignedAndInitialCharge("SUB_ALI", "AGR_1", "2088");
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_ALI");
        verify(refundCoordinator).executeRefundIfEnabled(77L);

        // 首扣 FAILED_PAYMENT（关单成功 + 关单未流转）与 UNKNOWN_PENDING_QUERY
        when(alipayGw.chargeRecurring(any())).thenReturn(
                GatewayRecurringChargeResult.failedPayment("BALANCE_NOT_ENOUGH", "余额不足"));
        when(orderTx.markClosedWithResultTx("BO_INIT", BillingOrderStatus.PENDING, 1L,
                BillingOrderStatus.FAILED, "BALANCE_NOT_ENOUGH", null))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(initOrder, true));
        when(subTx.markSignFailedIfPendingTx("SUB_ALI", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED))
                .thenReturn(List.of("SUB_ALI"));
        executor.handleAlipaySignedAndInitialCharge("SUB_ALI", "AGR_1", "2088");
        verify(unbindExecutor).executeUnbindAll(List.of("SUB_ALI"));

        when(alipayGw.chargeRecurring(any())).thenReturn(
                GatewayRecurringChargeResult.unknownPendingQuery("TIMEOUT", "处理中"));
        executor.handleAlipaySignedAndInitialCharge("SUB_ALI", "AGR_1", "2088");
        assertEquals(1.0, meterRegistry.counter("verse.billing.subscription.renewal.total",
                "provider", "ALIPAY", "outcome", "initial_unknown").count());

        // 2. Stripe 续费成功 Webhook：null subData / READY_FOR_FULFILLMENT / STOPPED_NEEDS_UNBIND
        GatewayWebhookEvent noDataEvt = new GatewayWebhookEvent("e0", "invoice.paid",
                GatewayWebhookAction.SUBSCRIPTION_RENEWAL_PAID, null, null, null, null, null, null, "{}", null);
        executor.handleStripeRenewalPaidWebhook(noDataEvt);

        GatewaySubscriptionWebhookData sData = new GatewaySubscriptionWebhookData(
                "SUB_S", "sub_s", "cus_s", "in_s", "subscription_cycle",
                NOW, NOW.plusMonths(1), false, "active", "card_declined", "卡被拒");
        GatewayWebhookEvent paidEvt = new GatewayWebhookEvent("e1", "invoice.paid",
                GatewayWebhookAction.SUBSCRIPTION_RENEWAL_PAID, null, null, "pi_1", 4200L, "USD", NOW, "{}", sData);
        BillingOrderDO cycOrd = order("BO_C2", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        when(subTx.recordStripeCyclePaidOrderTx("SUB_S", "sub_s", "in_s", "pi_1", 4200L, "USD", NOW))
                .thenReturn(BillingSubscriptionTxService.StripeCycleOrderResult.readyForFulfillment(cycOrd));
        executor.handleStripeRenewalPaidWebhook(paidEvt);
        verify(fulfillmentCoordinator).fulfillPaidOrder(eq(cycOrd), isNull(), any());

        when(subTx.recordStripeCyclePaidOrderTx("SUB_S", "sub_s", "in_s", "pi_1", 4200L, "USD", NOW))
                .thenReturn(BillingSubscriptionTxService.StripeCycleOrderResult.stoppedNeedsUnbind(
                        cycOrd, 88L, "SUB_S"));
        executor.handleStripeRenewalPaidWebhook(paidEvt);
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_S");
        verify(refundCoordinator).executeRefundIfEnabled(88L);

        // 3. Stripe 续费失败 Webhook：null subData / noop / 首次同步宽限期(含异常隔离) + 告警 / 幂等重放
        executor.handleStripeRenewalFailedWebhook(noDataEvt);
        GatewayWebhookEvent failEvt = new GatewayWebhookEvent("e2", "invoice.payment_failed",
                GatewayWebhookAction.SUBSCRIPTION_RENEWAL_FAILED, null, null, null, null, null, null, "{}", sData);
        when(subTx.recordPaymentFailureTx(PaymentProviderType.STRIPE, "SUB_S", "sub_s", "in_s",
                "card_declined", "卡被拒", true))
                .thenReturn(BillingSubscriptionTxService.FailureTransitionResult.noop());
        executor.handleStripeRenewalFailedWebhook(failEvt);

        BillingSubscriptionDO strSub = sub("SUB_S", BillingSubscriptionStatus.PAST_DUE, "STRIPE");
        doThrow(new RuntimeException("grace err")).when(fulfillmentPort).updatePlanGraceUntil(eq(100L), any());
        when(subTx.recordPaymentFailureTx(PaymentProviderType.STRIPE, "SUB_S", "sub_s", "in_s",
                "card_declined", "卡被拒", true))
                .thenReturn(new BillingSubscriptionTxService.FailureTransitionResult(
                        true, strSub, 2, 1, NOW.plusHours(72), true, false, false));
        executor.handleStripeRenewalFailedWebhook(failEvt);
        verify(noticeService).dispatchPaymentFailedAlerts(eq(strSub), eq(2), eq(1), eq(NOW.plusHours(72)), eq("卡被拒"));

        when(subTx.recordPaymentFailureTx(PaymentProviderType.STRIPE, "SUB_S", "sub_s", "in_s",
                "card_declined", "卡被拒", true))
                .thenReturn(new BillingSubscriptionTxService.FailureTransitionResult(
                        false, strSub, 2, 1, NOW.plusHours(72), false, false, true));
        executor.handleStripeRenewalFailedWebhook(failEvt);
    }

    @Test
    void stripePastDueRetryCoversBackfillAllChargeOutcomesExhaustedVerifyAndPrecheckFreeze() {
        // 1. null / 非 PAST_DUE / 缺网关 / SKIP
        executor.executeStripePastDueRetry(null);
        executor.executeStripePastDueRetry(sub("SUB_ACT", BillingSubscriptionStatus.ACTIVE, "STRIPE"));

        BillingSubscriptionDO pd = sub("SUB_PD", BillingSubscriptionStatus.PAST_DUE, "STRIPE");
        pd.setProviderSubscriptionId("sub_pd");
        pd.setProviderCustomerId("cus_pd");
        pd.setProviderLatestInvoiceId(null);
        pd.setGraceUntil(NOW.plusHours(48));

        when(registry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(null);
        executor.executeStripePastDueRetry(pd);
        when(registry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(stripeGw);

        when(subTx.claimStripePastDueRetryTx(pd))
                .thenReturn(BillingSubscriptionTxService.StripeRetryClaimResult.skip());
        executor.executeStripePastDueRetry(pd);

        // 2. 缺 latestInvoiceId 回查补齐：CANCELED -> applyProviderSyncSideEffects；无 invoiceId -> rollback；异常 -> rollback
        when(subTx.claimStripePastDueRetryTx(pd))
                .thenReturn(BillingSubscriptionTxService.StripeRetryClaimResult.claimed(pd, 2, false));
        when(stripeGw.queryAgreement("SUB_PD", "sub_pd")).thenReturn(new GatewayAgreementQueryResult(
                GatewayAgreementQueryResult.AgreementState.CANCELED, "sub_pd", "cus_pd", null, null, null, "canceled"));
        when(subTx.handleProviderSubscriptionSyncTx(PaymentProviderType.STRIPE, "SUB_PD", "sub_pd", true, true, false))
                .thenReturn(BillingSubscriptionTxService.ProviderSyncResult.unboundByProvider(pd, true));
        doThrow(new RuntimeException("notice err")).when(noticeService)
                .dispatchSubscriptionUnboundNotice(any(), any(), any());
        executor.executeStripePastDueRetry(pd);
        verify(fulfillmentPort).updatePlanGraceUntil(100L, null);

        when(stripeGw.queryAgreement("SUB_PD", "sub_pd")).thenReturn(new GatewayAgreementQueryResult(
                GatewayAgreementQueryResult.AgreementState.PAST_DUE, "sub_pd", "cus_pd", null, null, null, "past_due"));
        executor.executeStripePastDueRetry(pd);
        verify(subTx).rollbackStripeRetryOnTransientErrorTx("SUB_PD", 1);

        doThrow(new RuntimeException("net")).when(stripeGw).queryAgreement("SUB_PD", "sub_pd");
        executor.executeStripePastDueRetry(pd);

        // 3. 回查补齐 latestInvoiceId 后执行 chargeRecurring：PAID / UNBOUND_ON_PROVIDER / FAILED_PAYMENT(末次) / UNKNOWN
        org.mockito.Mockito.doReturn(new GatewayAgreementQueryResult(
                GatewayAgreementQueryResult.AgreementState.PAST_DUE, "sub_pd", "cus_pd", "in_fill",
                null, null, "past_due")).when(stripeGw).queryAgreement("SUB_PD", "sub_pd");
        BillingOrderDO paidCycleOrder = order("BO_SP", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        when(stripeGw.chargeRecurring(any())).thenReturn(GatewayRecurringChargeResult.paid(
                "pi_retry", "in_fill", 4200L, "USD", NOW, NOW, NOW.plusMonths(1)));
        when(subTx.recordStripeCyclePaidOrderTx("SUB_PD", "sub_pd", "in_fill", "pi_retry", 4200L, "USD", NOW))
                .thenReturn(BillingSubscriptionTxService.StripeCycleOrderResult.readyForFulfillment(paidCycleOrder));
        executor.executeStripePastDueRetry(pd);
        verify(subTx).fillLatestInvoiceIdIfAbsentTx("SUB_PD", "in_fill");
        verify(fulfillmentCoordinator).fulfillPaidOrder(eq(paidCycleOrder), isNull(), any());

        pd.setProviderLatestInvoiceId("in_fill");
        when(stripeGw.chargeRecurring(any())).thenReturn(
                GatewayRecurringChargeResult.unboundOnProvider("CANCELED", "已取消"));
        when(subTx.handleProviderSubscriptionSyncTx(PaymentProviderType.STRIPE, "SUB_PD", "sub_pd", true, null))
                .thenReturn(BillingSubscriptionTxService.ProviderSyncResult.unboundByProvider(pd, true));
        try {
            executor.executeStripePastDueRetry(pd);
        } catch (RuntimeException ignored) {
            // noticeService 仍被配置抛异常时复原
        }
        org.mockito.Mockito.reset(noticeService);

        when(subTx.claimStripePastDueRetryTx(pd))
                .thenReturn(BillingSubscriptionTxService.StripeRetryClaimResult.claimed(pd, 6, true));
        when(stripeGw.chargeRecurring(any())).thenReturn(
                GatewayRecurringChargeResult.failedPayment("card_declined", "余额不足"));
        when(subTx.markGraceExhaustedExpiredTx("SUB_PD", BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED))
                .thenReturn(true);
        executor.executeStripePastDueRetry(pd);
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_PD");
        verify(noticeService).dispatchPaymentFailedAlerts(eq(pd), eq(2), eq(6), any(), eq("余额不足"));

        when(stripeGw.chargeRecurring(any())).thenReturn(
                GatewayRecurringChargeResult.unknownPendingQuery("503", "retry"));
        executor.executeStripePastDueRetry(pd);
        verify(subTx).rollbackStripeRetryOnTransientErrorTx("SUB_PD", 5);

        // 4. EXHAUSTED_NEED_VERIFY：发票已付补履约 / 查询异常延后 5 分钟 / 未付终结 EXPIRED
        when(subTx.claimStripePastDueRetryTx(pd))
                .thenReturn(BillingSubscriptionTxService.StripeRetryClaimResult.exhaustedNeedVerify(pd));
        when(stripeGw.queryInvoice("in_fill")).thenReturn(new GatewayInvoiceQueryResult(
                GatewayInvoiceQueryResult.InvoiceState.PAID, "in_fill", "pi_v", 4200L, "USD",
                NOW, NOW, NOW.plusMonths(1), "paid"));
        when(subTx.recordStripeCyclePaidOrderTx("SUB_PD", "sub_pd", "in_fill", "pi_v", 4200L, "USD", NOW))
                .thenReturn(BillingSubscriptionTxService.StripeCycleOrderResult.readyForFulfillment(paidCycleOrder));
        executor.executeStripePastDueRetry(pd);

        doThrow(new RuntimeException("stripe 500")).when(stripeGw).queryInvoice("in_fill");
        executor.executeStripePastDueRetry(pd);
        verify(subTx).rescheduleSubscriptionRetryTx("SUB_PD", NOW.plusMinutes(5));

        org.mockito.Mockito.doReturn(new GatewayInvoiceQueryResult(
                GatewayInvoiceQueryResult.InvoiceState.OPEN, "in_fill", null, null, "USD",
                null, null, null, "open")).when(stripeGw).queryInvoice("in_fill");
        executor.executeStripePastDueRetry(pd);

        // 5. precheck 失败触发 freezeAndUnbind（租户停用 / 签约人降权 / 套餐已升级）
        BillingSubscriptionTxService.FrozenSubscription frozenItem =
                new BillingSubscriptionTxService.FrozenSubscription(pd, true, true);
        when(subTx.freezeSubscriptionsInNewTx(any(), any(), any(Boolean.class), eq(true)))
                .thenReturn(List.of(frozenItem));
        doThrow(new RuntimeException("unbind err")).when(unbindExecutor).executeUnbindBySubscriptionNo("SUB_PD");
        doThrow(new RuntimeException("notice err")).when(noticeService)
                .dispatchSubscriptionUnboundNotice(any(), any(), any());

        when(membership.findTenant(100L, true)).thenReturn(Optional.empty());
        executor.executeStripePastDueRetry(pd);

        when(membership.findTenant(100L, true)).thenReturn(Optional.of(tenantSnap(100L, TenantPlanTier.STANDARD)));
        when(membership.recipientRole(100L, 10L)).thenReturn("MEMBER");
        executor.executeStripePastDueRetry(pd);

        when(membership.recipientRole(100L, 10L)).thenReturn("ADMIN");
        when(membership.findTenant(100L, true)).thenReturn(Optional.of(tenantSnap(100L, TenantPlanTier.PREMIUM)));
        executor.executeStripePastDueRetry(pd);
        verify(subTx).freezeSubscriptionsInNewTx(List.of(pd),
                BillingSubscriptionCancelSource.PLAN_UPGRADED, true, true);
    }

    @Test
    void alipayRenewalAndPendingSignReconcileCoverAllBranches() {
        executor.executeAlipayRenewal(null);

        // 1. 同周期已有在途单 -> 推迟 2 分钟
        BillingSubscriptionDO ali = sub("SUB_A", BillingSubscriptionStatus.ACTIVE, "ALIPAY");
        ali.setProviderSubscriptionId("AGR_A");
        BillingOrderDO inFlight = order("BO_INF", BillingOrderSource.AUTO_RENEW_CYCLE, "ALIPAY");
        when(orderMapper.selectInFlightCycleOrder("SUB_A", 2)).thenReturn(inFlight);
        executor.executeAlipayRenewal(ali);
        verify(subTx).rescheduleSubscriptionRetryTx("SUB_A", NOW.plusMinutes(2));

        // 2. PAST_DUE 宽限期已耗尽（夜间也能即时终结）
        when(orderMapper.selectInFlightCycleOrder("SUB_A", 2)).thenReturn(null);
        BillingSubscriptionDO aliExh = sub("SUB_A", BillingSubscriptionStatus.PAST_DUE, "ALIPAY");
        aliExh.setRenewalAttemptCount(6);
        aliExh.setGraceUntil(NOW.minusMinutes(1));
        when(subTx.markGraceExhaustedExpiredTx("SUB_A", BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED))
                .thenReturn(true);
        executor.executeAlipayRenewal(aliExh);
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_A");

        // 3. 夜间不发代扣
        BillingSubscriptionRenewalExecutor nightExec = new BillingSubscriptionRenewalExecutor(
                properties, registry, subMapper, orderMapper, orderTx, subTx,
                fulfillmentCoordinator, refundCoordinator, unbindExecutor, noticeService,
                membership, fulfillmentPort, meterRegistry,
                Clock.fixed(Instant.parse("2026-12-19T18:00:00Z"), SHANGHAI));
        nightExec.executeAlipayRenewal(ali);
        verify(subTx, never()).createAlipayCycleInitOrderTx(eq(ali), anyInt(), anyInt());

        // 4. non-CREATED init 收敛（EXISTING: PAID / FULFILLED / FAILED / INIT；IN_FLIGHT_CYCLE_EXISTS）
        BillingOrderDO exOrd = order("BO_EX", BillingOrderSource.AUTO_RENEW_CYCLE, "ALIPAY");
        exOrd.setStatus(BillingOrderStatus.PAID.name());
        when(subTx.createAlipayCycleInitOrderTx(ali, 2, 1))
                .thenReturn(BillingSubscriptionTxService.AlipayCycleInitResult.existing(exOrd));
        executor.executeAlipayRenewal(ali);
        verify(fulfillmentCoordinator).fulfillPaidOrder(exOrd, null);

        exOrd.setStatus(BillingOrderStatus.FULFILLED.name());
        when(subTx.onOrderFulfilledTx(eq(exOrd), isNull(), eq("AGR_A"), any(), isNull(), isNull()))
                .thenReturn(List.of());
        executor.executeAlipayRenewal(ali);

        exOrd.setStatus(BillingOrderStatus.FAILED.name());
        when(subTx.recordPaymentFailureTx(eq(PaymentProviderType.ALIPAY), eq("SUB_A"),
                isNull(), isNull(), any(), anyString(), eq(false)))
                .thenReturn(new BillingSubscriptionTxService.FailureTransitionResult(
                        true, ali, 2, 6, NOW, true, true, false));
        executor.executeAlipayRenewal(ali);

        exOrd.setStatus(BillingOrderStatus.INIT.name());
        executor.executeAlipayRenewal(ali);

        when(subTx.createAlipayCycleInitOrderTx(ali, 2, 1))
                .thenReturn(BillingSubscriptionTxService.AlipayCycleInitResult.inFlightCycleExists(exOrd));
        executor.executeAlipayRenewal(ali);

        // 5. CREATED -> chargeRecurring 四种结果（PAID / UNBOUND_ON_PROVIDER / FAILED_PAYMENT / UNKNOWN）
        BillingOrderDO createdOrd = order("BO_NEW_C", BillingOrderSource.AUTO_RENEW_CYCLE, "ALIPAY");
        createdOrd.setStatus(BillingOrderStatus.INIT.name());
        createdOrd.setClientRequestId("cyc-SUB_A-c2-a1");
        when(subTx.createAlipayCycleInitOrderTx(ali, 2, 1))
                .thenReturn(BillingSubscriptionTxService.AlipayCycleInitResult.created(createdOrd));
        when(alipayGw.chargeRecurring(any())).thenReturn(
                GatewayRecurringChargeResult.paid("tr_c", null, 29900L, "CNY", NOW, null, null));
        when(orderTx.applySyncPaidTx(eq("BO_NEW_C"), eq(PaymentProviderType.ALIPAY), any()))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT, createdOrd, null, null));
        executor.executeAlipayRenewal(ali);

        when(alipayGw.chargeRecurring(any())).thenReturn(
                GatewayRecurringChargeResult.unboundOnProvider("UNSIGN", "已解约"));
        when(subTx.handleProviderSubscriptionSyncTx(PaymentProviderType.ALIPAY, "SUB_A", "AGR_A", true, null))
                .thenReturn(BillingSubscriptionTxService.ProviderSyncResult.unboundByProvider(ali, true));
        executor.executeAlipayRenewal(ali);

        when(alipayGw.chargeRecurring(any())).thenReturn(
                GatewayRecurringChargeResult.failedPayment("FAIL", "余额不足"));
        executor.executeAlipayRenewal(ali);

        when(alipayGw.chargeRecurring(any())).thenReturn(
                GatewayRecurringChargeResult.unknownPendingQuery("10003", "处理中"));
        executor.executeAlipayRenewal(ali);

        executor.onAlipayCycleFailureConfirmed(" ", "c", "m");

        // 6. reconcilePendingSign 全路径
        executor.reconcilePendingSign(null);
        executor.reconcilePendingSign(ali);

        // 6.1 initialOrder 缺失
        BillingSubscriptionDO psMissing = sub("SUB_PS0", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        psMissing.setInitialOrderNo("BO_NONE");
        when(subTx.markSignFailedIfPendingTx("SUB_PS0", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED))
                .thenReturn(List.of());
        executor.reconcilePendingSign(psMissing);
        verify(subTx).markSignFailedIfPendingTx("SUB_PS0", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED);

        // 6.2 initialOrder 已关闭：支付宝查协议 ACTIVE 绑定再关闭；查协议异常延后 2 分钟
        BillingSubscriptionDO psClosed = sub("SUB_PS1", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        psClosed.setInitialOrderNo("BO_CL");
        BillingOrderDO closedOrd = order("BO_CL", BillingOrderSource.AUTO_RENEW_INITIAL, "ALIPAY");
        closedOrd.setStatus(BillingOrderStatus.EXPIRED.name());
        when(orderMapper.selectByOrderNo("BO_CL")).thenReturn(closedOrd);
        when(alipayGw.queryAgreement("SUB_PS1", null)).thenReturn(new GatewayAgreementQueryResult(
                GatewayAgreementQueryResult.AgreementState.ACTIVE, "AGR_LATE", "2088", null, null, null, "NORMAL"));
        when(subTx.markSignFailedIfPendingTx("SUB_PS1", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED))
                .thenReturn(List.of("SUB_PS1"));
        executor.reconcilePendingSign(psClosed);
        verify(subMapper).casBindProviderAgreement("SUB_PS1", 1L, "AGR_LATE", "2088");

        when(alipayGw.queryAgreement("SUB_PS1", null)).thenThrow(new RuntimeException("err"));
        executor.reconcilePendingSign(psClosed);
        verify(subTx).reschedulePendingSignTx(psClosed, NOW.plusMinutes(2));

        // 6.3 initialOrder 已 FULFILLED：Stripe 补查 queryOrder 成功与异常
        BillingSubscriptionDO psFul = sub("SUB_PS2", BillingSubscriptionStatus.PENDING_SIGN, "STRIPE");
        psFul.setInitialOrderNo("BO_FUL");
        BillingOrderDO fulOrd = order("BO_FUL", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        fulOrd.setStatus(BillingOrderStatus.FULFILLED.name());
        fulOrd.setProviderSessionId("cs_f");
        when(orderMapper.selectByOrderNo("BO_FUL")).thenReturn(fulOrd);
        when(stripeGw.queryOrder("BO_FUL", "cs_f", null)).thenReturn(new GatewayOrderQueryResult(
                GatewayPaymentState.PAID, "pi_f", 3696L, "USD", NOW, "paid",
                "sub_f", "cus_f", "in_f", NOW, NOW.plusMonths(1)));
        when(subTx.onOrderFulfilledTx(eq(fulOrd), isNull(), eq("sub_f"), eq("cus_f"), eq(NOW), eq(NOW.plusMonths(1))))
                .thenReturn(List.of());
        executor.reconcilePendingSign(psFul);
        verify(subTx).onOrderFulfilledTx(eq(fulOrd), isNull(), eq("sub_f"),
                eq("cus_f"), eq(NOW), eq(NOW.plusMonths(1)));

        when(stripeGw.queryOrder("BO_FUL", "cs_f", null)).thenThrow(new RuntimeException("net"));
        executor.reconcilePendingSign(psFul);

        // 6.4 首单 PENDING + 支付宝已绑协议 ID -> 查单 PAID 结算（禁重扣）与查单异常延后
        BillingSubscriptionDO psBound = sub("SUB_PS3", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        psBound.setInitialOrderNo("BO_P3");
        psBound.setProviderSubscriptionId("AGR_B3");
        BillingOrderDO p3Ord = order("BO_P3", BillingOrderSource.AUTO_RENEW_INITIAL, "ALIPAY");
        when(orderMapper.selectByOrderNo("BO_P3")).thenReturn(p3Ord);
        when(alipayGw.queryOrder("BO_P3", null, null)).thenReturn(new GatewayOrderQueryResult(
                GatewayPaymentState.PAID, "tr_p3", 26312L, "CNY", NOW, "TRADE_SUCCESS",
                "AGR_B3", "2088", null, null, null));
        when(orderTx.applySyncPaidTx(eq("BO_P3"), eq(PaymentProviderType.ALIPAY), any()))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT, p3Ord, null, null));
        executor.reconcilePendingSign(psBound);
        verify(fulfillmentCoordinator).fulfillPaidOrder(eq(p3Ord), isNull(), any());

        when(alipayGw.queryOrder("BO_P3", null, null)).thenThrow(new RuntimeException("timeout"));
        executor.reconcilePendingSign(psBound);

        // 6.5 首单 PENDING + 支付宝未绑协议 ID -> 查协议 ACTIVE 触发首扣，异常时延后
        BillingSubscriptionDO psUnbound = sub("SUB_PS4", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        psUnbound.setInitialOrderNo("BO_P4");
        BillingOrderDO p4Ord = order("BO_P4", BillingOrderSource.AUTO_RENEW_INITIAL, "ALIPAY");
        when(orderMapper.selectByOrderNo("BO_P4")).thenReturn(p4Ord);
        when(alipayGw.queryAgreement("SUB_PS4", null)).thenReturn(new GatewayAgreementQueryResult(
                GatewayAgreementQueryResult.AgreementState.ACTIVE, "AGR_P4", "2088", null, null, null, "NORMAL"));
        when(subTx.bindAlipayAgreementOnSignTx("SUB_PS4", "AGR_P4", "2088"))
                .thenReturn(BillingSubscriptionTxService.AlipaySignBindResult.ignored());
        executor.reconcilePendingSign(psUnbound);
        verify(subTx).bindAlipayAgreementOnSignTx("SUB_PS4", "AGR_P4", "2088");

        when(alipayGw.queryAgreement("SUB_PS4", null)).thenThrow(new RuntimeException("timeout"));
        executor.reconcilePendingSign(psUnbound);
    }

    private static TenantAccessPort.TenantSnapshot tenantSnap(Long tenantId, TenantPlanTier tier) {
        return new TenantAccessPort.TenantSnapshot(
                tenantId, "Team", "TEAM", tier, 2L, 10L, 1, 600, 1000000, 1, 1, 1);
    }

    private static BillingSubscriptionDO sub(String subNo, BillingSubscriptionStatus status, String provider) {
        BillingSubscriptionDO s = new BillingSubscriptionDO();
        s.setSubscriptionNo(subNo);
        s.setTenantId(100L);
        s.setSubscriberUserId(10L);
        s.setPlanTier("STANDARD");
        s.setBillingCycle("MONTHLY");
        s.setProvider(provider);
        s.setCurrency("STRIPE".equals(provider) ? "USD" : "CNY");
        s.setRecurringAmountMinor("STRIPE".equals(provider) ? 4200L : 29900L);
        s.setStatus(status.name());
        s.setCycleSeq(1);
        s.setRenewalAttemptCount(0);
        s.setVersion(1L);
        return s;
    }

    private static BillingOrderDO order(String orderNo, BillingOrderSource source, String provider) {
        BillingOrderDO o = new BillingOrderDO();
        o.setOrderNo(orderNo);
        o.setTenantId(100L);
        o.setOperatorId(10L);
        o.setOrderType(BillingOrderType.UPGRADE.name());
        o.setOrderSource(source.name());
        o.setTargetPlanTier("STANDARD");
        o.setBillingCycle("MONTHLY");
        o.setProvider(provider);
        o.setCurrency("STRIPE".equals(provider) ? "USD" : "CNY");
        o.setAmountMinor("STRIPE".equals(provider) ? 3696L : 26312L);
        o.setStatus(BillingOrderStatus.PENDING.name());
        o.setVersion(1L);
        return o;
    }
}
