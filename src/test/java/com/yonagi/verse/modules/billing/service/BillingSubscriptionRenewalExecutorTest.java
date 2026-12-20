package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayInvoiceQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeResult;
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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BillingSubscriptionRenewalExecutorTest {

    // 2026-02-01 10:00:00 Asia/Shanghai (daytime window for Alipay)
    private static final Clock DAYTIME_CLOCK =
            Clock.fixed(Instant.parse("2026-02-01T02:00:00Z"), ZoneId.of("Asia/Shanghai"));

    private BillingGatewayRegistry gatewayRegistry;
    private BillingSubscriptionMapper subMapper;
    private BillingOrderMapper orderMapper;
    private BillingOrderTxService orderTxService;
    private BillingSubscriptionTxService subTxService;
    private BillingFulfillmentCoordinator fulfillmentCoordinator;
    private BillingRefundCoordinator refundCoordinator;
    private BillingRemoteUnbindExecutor unbindExecutor;
    private BillingSubscriptionNoticeService noticeService;
    private TenantMembershipPort membership;
    private TenantPlanFulfillmentPort fulfillmentPort;
    private BillingSubscriptionRenewalExecutor executor;

    @BeforeEach
    void setUp() {
        BillingProperties props = new BillingProperties();
        props.setNotifyBaseUrl("https://api.example.com");
        gatewayRegistry = mock(BillingGatewayRegistry.class);
        subMapper = mock(BillingSubscriptionMapper.class);
        orderMapper = mock(BillingOrderMapper.class);
        orderTxService = mock(BillingOrderTxService.class);
        subTxService = mock(BillingSubscriptionTxService.class);
        fulfillmentCoordinator = mock(BillingFulfillmentCoordinator.class);
        refundCoordinator = mock(BillingRefundCoordinator.class);
        unbindExecutor = mock(BillingRemoteUnbindExecutor.class);
        noticeService = mock(BillingSubscriptionNoticeService.class);
        membership = mock(TenantMembershipPort.class);
        fulfillmentPort = mock(TenantPlanFulfillmentPort.class);

        executor = new BillingSubscriptionRenewalExecutor(
                props, gatewayRegistry, subMapper, orderMapper, orderTxService, subTxService,
                fulfillmentCoordinator, refundCoordinator, unbindExecutor, noticeService,
                membership, fulfillmentPort, new SimpleMeterRegistry(), DAYTIME_CLOCK);
    }

    @Test
    void alipayInitialChargeFailureImmediatelyUnbindsAgreementPreventingZombieProtocol() {
        BillingSubscriptionDO sub = sampleSub("SUB_ALI_1", "ALIPAY", "PENDING_SIGN", "AGR_1");
        BillingOrderDO initOrder = new BillingOrderDO();
        initOrder.setOrderNo("BO_INIT_1");
        initOrder.setOrderType(BillingOrderType.UPGRADE.name());
        initOrder.setOrderSource(BillingOrderSource.AUTO_RENEW_INITIAL.name());
        initOrder.setTargetPlanTier("STANDARD");
        initOrder.setCurrency("CNY");
        initOrder.setAmountMinor(26312L);
        initOrder.setStatus(BillingOrderStatus.PENDING.name());
        initOrder.setVersion(1L);

        when(subTxService.bindAlipayAgreementOnSignTx("SUB_ALI_1", "AGR_1", "2088_1"))
                .thenReturn(BillingSubscriptionTxService.AlipaySignBindResult.readyForInitialCharge(sub, initOrder));

        RecurringPaymentGateway alipayGw = mock(RecurringPaymentGateway.class);
        when(gatewayRegistry.findRecurringSettlementGateway(PaymentProviderType.ALIPAY)).thenReturn(alipayGw);
        when(alipayGw.chargeRecurring(any(GatewayRecurringChargeCommand.class)))
                .thenReturn(GatewayRecurringChargeResult.failedPayment("ACQ.BUYER_BALANCE_NOT_ENOUGH", "余额不足"));
        when(orderTxService.markClosedWithResultTx(eq("BO_INIT_1"), eq(BillingOrderStatus.PENDING), eq(1L),
                eq(BillingOrderStatus.FAILED), eq("ACQ.BUYER_BALANCE_NOT_ENOUGH"), eq(null)))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(initOrder, true));
        when(subTxService.markSignFailedIfPendingTx("SUB_ALI_1", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED))
                .thenReturn(List.of("SUB_ALI_1"));

        executor.handleAlipaySignedAndInitialCharge("SUB_ALI_1", "AGR_1", "2088_1");

        verify(orderTxService).markClosedWithResultTx(eq("BO_INIT_1"), eq(BillingOrderStatus.PENDING), eq(1L),
                eq(BillingOrderStatus.FAILED), eq("ACQ.BUYER_BALANCE_NOT_ENOUGH"), eq(null));
        verify(unbindExecutor).executeUnbindAll(List.of("SUB_ALI_1"));
    }

    @Test
    void stoppedStripeCycleExecutesRefundAndAlipayExistingFailedOrderConvergesWithoutBusyLoop() {
        // B-03：已停用订阅收到 Stripe 迟到扣款 -> 同时触发远程解绑与原路退款执行
        com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionWebhookData subData =
                new com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionWebhookData(
                        "SUB_STOPPED", "sub_stripe_stop", "cus_stop", "in_late_stop",
                        null, null, null, null, null, null, null, null);
        com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent paidEvt =
                new com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent(
                        "evt_stop_1", "invoice.paid",
                        com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction.SUBSCRIPTION_RENEWAL_PAID,
                        null, null, "pi_late_stop", 4200L, "USD", LocalDateTime.of(2026, 2, 1, 10, 0), "{}", subData);
        BillingOrderDO refundingOrder = new BillingOrderDO();
        refundingOrder.setOrderNo("BO_STOP_REF");
        when(subTxService.recordStripeCyclePaidOrderTx(
                eq("SUB_STOPPED"), eq("sub_stripe_stop"), eq("in_late_stop"), eq("pi_late_stop"),
                eq(4200L), eq("USD"), any()))
                .thenReturn(BillingSubscriptionTxService.StripeCycleOrderResult.stoppedNeedsUnbind(
                        refundingOrder, 999L, "SUB_STOPPED"));

        executor.handleStripeRenewalPaidWebhook(paidEvt);

        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_STOPPED");
        verify(refundCoordinator).executeRefundIfEnabled(999L);

        // B-13：支付宝周期单 EXISTING 且已 FAILED 关闭 -> 直接收敛到 onAlipayCycleFailureConfirmed，绝不忙等死循环
        BillingSubscriptionDO sub = sampleSub("SUB_ALI_CONV", "ALIPAY", "ACTIVE", "AGR_CONV");
        stubActiveTenantAndAdmin(100L, 10L, TenantPlanTier.STANDARD);
        RecurringPaymentGateway alipayGw = mock(RecurringPaymentGateway.class);
        when(gatewayRegistry.findRecurringSettlementGateway(PaymentProviderType.ALIPAY)).thenReturn(alipayGw);
        BillingOrderDO existingFailed = new BillingOrderDO();
        existingFailed.setOrderNo("BO_CYC_OLD_FAIL");
        existingFailed.setStatus(BillingOrderStatus.FAILED.name());
        existingFailed.setFailureCode("ACQ.PAYMENT_FAIL");
        when(subTxService.createAlipayCycleInitOrderTx(sub, 2, 1))
                .thenReturn(BillingSubscriptionTxService.AlipayCycleInitResult.existing(existingFailed));
        when(subTxService.recordPaymentFailureTx(eq(PaymentProviderType.ALIPAY), eq("SUB_ALI_CONV"),
                eq(null), eq(null), eq("ACQ.PAYMENT_FAIL"), anyString(), eq(false)))
                .thenReturn(BillingSubscriptionTxService.FailureTransitionResult.noop());

        executor.executeAlipayRenewal(sub);

        verify(alipayGw, never()).chargeRecurring(any());
        verify(subTxService).recordPaymentFailureTx(eq(PaymentProviderType.ALIPAY), eq("SUB_ALI_CONV"),
                eq(null), eq(null), eq("ACQ.PAYMENT_FAIL"), anyString(), eq(false));

        // B-07：reconcilePendingSign 发现支付宝已绑定协议 ID 且首单仍在途 -> 只查单不重复发起首扣
        BillingSubscriptionDO aliPendingBound = sampleSub("SUB_ALI_PBOUND", "ALIPAY", "PENDING_SIGN", "AGR_BOUND");
        aliPendingBound.setInitialOrderNo("BO_INIT_BOUND");
        BillingOrderDO openInitOrder = new BillingOrderDO();
        openInitOrder.setOrderNo("BO_INIT_BOUND");
        openInitOrder.setProviderSessionId("SUB_ALI_PBOUND");
        openInitOrder.setStatus(BillingOrderStatus.PENDING.name());
        openInitOrder.setVersion(1L);
        when(orderMapper.selectByOrderNo("BO_INIT_BOUND")).thenReturn(openInitOrder);
        when(alipayGw.queryOrder("BO_INIT_BOUND", "SUB_ALI_PBOUND", null))
                .thenReturn(new com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult(
                        com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState.PENDING,
                        null, null, null, null, "WAIT"));

        executor.reconcilePendingSign(aliPendingBound);

        verify(alipayGw).queryOrder("BO_INIT_BOUND", "SUB_ALI_PBOUND", null);
        verify(subTxService, never()).bindAlipayAgreementOnSignTx(eq("SUB_ALI_PBOUND"), anyString(), any());
        verify(subTxService).reschedulePendingSignTx(eq(aliPendingBound), any());
    }

    @Test
    void stripePastDueAttempt6VerifiesInvoiceBeforeExpiringAndRecoversIfAlreadyPaid() {
        BillingSubscriptionDO sub = sampleSub("SUB_STR_1", "STRIPE", "PAST_DUE", "sub_stripe_1");
        sub.setProviderLatestInvoiceId("in_open_1");
        sub.setRenewalAttemptCount(6);
        sub.setGraceUntil(LocalDateTime.of(2026, 2, 1, 9, 0));

        stubActiveTenantAndAdmin(100L, 10L, TenantPlanTier.STANDARD);
        RecurringPaymentGateway stripeGw = mock(RecurringPaymentGateway.class);
        when(gatewayRegistry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(stripeGw);
        when(subTxService.claimStripePastDueRetryTx(sub))
                .thenReturn(BillingSubscriptionTxService.StripeRetryClaimResult.exhaustedNeedVerify(sub));

        // 1. 终结前查发票发现其实已支付 -> 补录恢复 ACTIVE，绝不误解约
        when(stripeGw.queryInvoice("in_open_1")).thenReturn(new GatewayInvoiceQueryResult(
                GatewayInvoiceQueryResult.InvoiceState.PAID, "in_open_1", "pi_paid_6",
                4200L, "USD", LocalDateTime.of(2026, 2, 1, 9, 55),
                LocalDateTime.of(2026, 2, 1, 9, 55), LocalDateTime.of(2026, 3, 1, 9, 55), "paid"));
        BillingOrderDO cycleOrder = new BillingOrderDO();
        cycleOrder.setOrderNo("BO_CYC_6");
        cycleOrder.setStatus(BillingOrderStatus.PAID.name());
        when(subTxService.recordStripeCyclePaidOrderTx(
                eq("SUB_STR_1"), eq("sub_stripe_1"), eq("in_open_1"), eq("pi_paid_6"),
                eq(4200L), eq("USD"), any()))
                .thenReturn(BillingSubscriptionTxService.StripeCycleOrderResult.readyForFulfillment(cycleOrder));

        executor.executeStripePastDueRetry(sub);
        verify(fulfillmentCoordinator).fulfillPaidOrder(eq(cycleOrder), eq(null), any());
        verify(subTxService, never()).markGraceExhaustedExpiredTx(anyString(), any());

        // 2. 终结前查发票仍未付 -> 置 EXPIRED + 清租户宽限期 + 立即远程解约
        when(stripeGw.queryInvoice("in_open_1")).thenReturn(new GatewayInvoiceQueryResult(
                GatewayInvoiceQueryResult.InvoiceState.OPEN, "in_open_1", null,
                null, "USD", null, null, null, "open"));
        when(subTxService.markGraceExhaustedExpiredTx("SUB_STR_1",
                BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED)).thenReturn(true);

        executor.executeStripePastDueRetry(sub);
        verify(fulfillmentPort).updatePlanGraceUntil(100L, null);
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_STR_1");
    }

    @Test
    void stripePastDueTransientErrorRollsBackAttemptCountWithoutSendingAlert() {
        BillingSubscriptionDO sub = sampleSub("SUB_STR_2", "STRIPE", "PAST_DUE", "sub_stripe_2");
        sub.setProviderLatestInvoiceId("in_open_2");
        sub.setRenewalAttemptCount(2);

        stubActiveTenantAndAdmin(100L, 10L, TenantPlanTier.STANDARD);
        RecurringPaymentGateway stripeGw = mock(RecurringPaymentGateway.class);
        when(gatewayRegistry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(stripeGw);
        when(subTxService.claimStripePastDueRetryTx(sub))
                .thenReturn(BillingSubscriptionTxService.StripeRetryClaimResult.claimed(sub, 3, false));
        when(stripeGw.chargeRecurring(any(GatewayRecurringChargeCommand.class)))
                .thenReturn(GatewayRecurringChargeResult.unknownPendingQuery("RATE_LIMITED", "429"));

        executor.executeStripePastDueRetry(sub);

        verify(subTxService).rollbackStripeRetryOnTransientErrorTx("SUB_STR_2", 2);
        verify(noticeService, never()).dispatchPaymentFailedAlerts(any(), anyInt(), anyInt(), any(), any());
    }

    @Test
    void alipayDaytimeRenewalHandlesManualOrderConflictAndPaymentFailureAlert() {
        BillingSubscriptionDO sub = sampleSub("SUB_ALI_2", "ALIPAY", "ACTIVE", "AGR_2");
        stubActiveTenantAndAdmin(100L, 10L, TenantPlanTier.STANDARD);

        RecurringPaymentGateway alipayGw = mock(RecurringPaymentGateway.class);
        when(gatewayRegistry.findRecurringSettlementGateway(PaymentProviderType.ALIPAY)).thenReturn(alipayGw);

        // 1. 与管理员在途手工单冲突 -> 直接返回不调网关、不进 PAST_DUE、不发预警
        when(subTxService.createAlipayCycleInitOrderTx(sub, 2, 1))
                .thenReturn(BillingSubscriptionTxService.AlipayCycleInitResult.conflictManualActive());
        executor.executeAlipayRenewal(sub);
        verify(alipayGw, never()).chargeRecurring(any());
        verify(noticeService, never()).dispatchPaymentFailedAlerts(any(), anyInt(), anyInt(), any(), any());

        // 2. 正常扣款明确失败 -> 关 INIT + 进 PAST_DUE + 同步宽限期 + 发双通道预警
        BillingOrderDO cycleInit = new BillingOrderDO();
        cycleInit.setOrderNo("BO_CYC_2");
        cycleInit.setClientRequestId("cyc-SUB_ALI_2-c2-a1");
        cycleInit.setCurrency("CNY");
        cycleInit.setAmountMinor(29900L);
        cycleInit.setVersion(0L);
        when(subTxService.createAlipayCycleInitOrderTx(sub, 2, 1))
                .thenReturn(BillingSubscriptionTxService.AlipayCycleInitResult.created(cycleInit));
        when(alipayGw.chargeRecurring(any(GatewayRecurringChargeCommand.class)))
                .thenReturn(GatewayRecurringChargeResult.failedPayment("ACQ.PAYMENT_FAIL", "余额不足"));

        LocalDateTime graceUntil = LocalDateTime.of(2026, 2, 4, 10, 0);
        when(subTxService.recordPaymentFailureTx(
                eq(PaymentProviderType.ALIPAY), eq("SUB_ALI_2"), eq(null), eq(null),
                eq("ACQ.PAYMENT_FAIL"), eq("余额不足"), eq(false)))
                .thenReturn(new BillingSubscriptionTxService.FailureTransitionResult(
                        true, sub, 2, 1, graceUntil, true, false));

        executor.executeAlipayRenewal(sub);

        verify(orderTxService).markClosedTx(eq("BO_CYC_2"), eq(BillingOrderStatus.INIT), eq(0L),
                eq(BillingOrderStatus.FAILED), eq("ACQ.PAYMENT_FAIL"), eq(null));
        verify(fulfillmentPort).updatePlanGraceUntil(100L, graceUntil);
        verify(noticeService).dispatchPaymentFailedAlerts(sub, 2, 1, graceUntil, "余额不足");
    }

    private void stubActiveTenantAndAdmin(Long tenantId, Long userId, TenantPlanTier tier) {
        when(membership.findTenant(tenantId, true)).thenReturn(Optional.of(
                new TenantAccessPort.TenantSnapshot(tenantId, "TeamA", "TEAM", tier, 1L, userId, 1, 60, 60000, 1, 1, 1)));
        when(membership.recipientRole(tenantId, userId)).thenReturn("SUPER_ADMIN");
    }

    private static BillingSubscriptionDO sampleSub(String subNo, String provider, String status, String providerSubId) {
        BillingSubscriptionDO sub = new BillingSubscriptionDO();
        sub.setSubscriptionNo(subNo);
        sub.setTenantId(100L);
        sub.setSubscriberUserId(10L);
        sub.setProvider(provider);
        sub.setCurrency("ALIPAY".equals(provider) ? "CNY" : "USD");
        sub.setPlanTier("STANDARD");
        sub.setRecurringAmountMinor("ALIPAY".equals(provider) ? 29900L : 4200L);
        sub.setStatus(status);
        sub.setProviderSubscriptionId(providerSubId);
        sub.setCycleSeq(1);
        sub.setVersion(1L);
        return sub;
    }
}
