package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionSchedulePolicy;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayAgreementQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayInvoiceQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionWebhookData;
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
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/**
 * 月付自动续费扣款、支付宝首扣、宽限期 12 小时重试、在途核验与签约对账编排执行器（所有远程调用均在数据库事务外执行）。
 */
@Slf4j
@Service
public class BillingSubscriptionRenewalExecutor {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> ADMIN_ROLES = Set.of("ADMIN", "SUPER_ADMIN");

    private final BillingProperties properties;
    private final BillingGatewayRegistry gatewayRegistry;
    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingOrderMapper orderMapper;
    private final BillingOrderTxService orderTxService;
    private final BillingSubscriptionTxService subscriptionTxService;
    private final BillingFulfillmentCoordinator fulfillmentCoordinator;
    private final BillingRefundCoordinator refundCoordinator;
    private final BillingRemoteUnbindExecutor remoteUnbindExecutor;
    private final BillingSubscriptionNoticeService noticeService;
    private final TenantMembershipPort tenantMembership;
    private final TenantPlanFulfillmentPort tenantFulfillmentPort;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    @Autowired
    public BillingSubscriptionRenewalExecutor(BillingProperties properties,
                                              BillingGatewayRegistry gatewayRegistry,
                                              BillingSubscriptionMapper subscriptionMapper,
                                              BillingOrderMapper orderMapper,
                                              BillingOrderTxService orderTxService,
                                              BillingSubscriptionTxService subscriptionTxService,
                                              BillingFulfillmentCoordinator fulfillmentCoordinator,
                                              BillingRefundCoordinator refundCoordinator,
                                              BillingRemoteUnbindExecutor remoteUnbindExecutor,
                                              BillingSubscriptionNoticeService noticeService,
                                              TenantMembershipPort tenantMembership,
                                              TenantPlanFulfillmentPort tenantFulfillmentPort,
                                              MeterRegistry meterRegistry) {
        this(properties, gatewayRegistry, subscriptionMapper, orderMapper, orderTxService, subscriptionTxService,
                fulfillmentCoordinator, refundCoordinator, remoteUnbindExecutor, noticeService, tenantMembership,
                tenantFulfillmentPort, meterRegistry, Clock.system(SHANGHAI));
    }

    /** 支持固定时钟的单测构造器。 */
    public BillingSubscriptionRenewalExecutor(BillingProperties properties,
                                              BillingGatewayRegistry gatewayRegistry,
                                              BillingSubscriptionMapper subscriptionMapper,
                                              BillingOrderMapper orderMapper,
                                              BillingOrderTxService orderTxService,
                                              BillingSubscriptionTxService subscriptionTxService,
                                              BillingFulfillmentCoordinator fulfillmentCoordinator,
                                              BillingRefundCoordinator refundCoordinator,
                                              BillingRemoteUnbindExecutor remoteUnbindExecutor,
                                              BillingSubscriptionNoticeService noticeService,
                                              TenantMembershipPort tenantMembership,
                                              TenantPlanFulfillmentPort tenantFulfillmentPort,
                                              MeterRegistry meterRegistry,
                                              Clock clock) {
        this.properties = properties;
        this.gatewayRegistry = gatewayRegistry;
        this.subscriptionMapper = subscriptionMapper;
        this.orderMapper = orderMapper;
        this.orderTxService = orderTxService;
        this.subscriptionTxService = subscriptionTxService;
        this.fulfillmentCoordinator = fulfillmentCoordinator;
        this.refundCoordinator = refundCoordinator;
        this.remoteUnbindExecutor = remoteUnbindExecutor;
        this.noticeService = noticeService;
        this.tenantMembership = tenantMembership;
        this.tenantFulfillmentPort = tenantFulfillmentPort;
        this.meterRegistry = meterRegistry;
        this.clock = clock == null ? Clock.system(SHANGHAI) : clock;
    }

    /**
     * 支付宝 {@code dut_user_sign} 签约成功回调或主动对账发现签约生效后，执行首月代扣并完成开通激活；
     * 若首单已关/签约人已失效/首扣明确失败，自动解约杜绝僵尸免密协议。
     */
    public void handleAlipaySignedAndInitialCharge(String subscriptionNo,
                                                   String providerSubscriptionId,
                                                   String providerCustomerId) {
        BillingSubscriptionTxService.AlipaySignBindResult bindResult =
                subscriptionTxService.bindAlipayAgreementOnSignTx(
                        subscriptionNo, providerSubscriptionId, providerCustomerId);
        if (bindResult.outcome() == BillingSubscriptionTxService.AlipaySignBindResult.Outcome.NEEDS_IMMEDIATE_UNBIND) {
            remoteUnbindExecutor.executeUnbindBySubscriptionNo(bindResult.unbindSubscriptionNo());
            return;
        }
        if (bindResult.outcome() != BillingSubscriptionTxService.AlipaySignBindResult.Outcome.READY_FOR_INITIAL_CHARGE) {
            return;
        }

        BillingSubscriptionDO sub = bindResult.subscription();
        BillingOrderDO initialOrder = bindResult.initialOrder();
        RecurringPaymentGateway gateway = gatewayRegistry.findRecurringSettlementGateway(PaymentProviderType.ALIPAY);
        if (gateway == null) {
            log.warn("alipay_initial_charge_gateway_missing subNo={} orderNo={}",
                    sub.getSubscriptionNo(), initialOrder.getOrderNo());
            return;
        }

        TenantPlanTier targetTier = TenantPlanTier.fromCode(initialOrder.getTargetPlanTier());
        BillingOrderType orderType = BillingOrderType.fromCode(initialOrder.getOrderType());
        boolean discounted = BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88.equals(
                initialOrder.getDiscountCode());
        String subject = BillingPricingPolicy.buildAutoRenewOrderSubject(
                BillingOrderSource.AUTO_RENEW_INITIAL, orderType, targetTier, discounted);

        GatewayRecurringChargeCommand chargeCmd = new GatewayRecurringChargeCommand(
                initialOrder.getOrderNo(),
                sub.getSubscriptionNo(),
                sub.getProviderSubscriptionId(),
                null,
                subject,
                BillingCurrency.fromCode(initialOrder.getCurrency()),
                initialOrder.getAmountMinor(),
                buildNotifyUrl(PaymentProviderType.ALIPAY),
                "init-charge-" + initialOrder.getOrderNo());

        GatewayRecurringChargeResult chargeResult = gateway.chargeRecurring(chargeCmd);
        switch (chargeResult.state()) {
            case PAID -> {
                GatewayOrderQueryResult queryResult = new GatewayOrderQueryResult(
                        GatewayPaymentState.PAID,
                        chargeResult.providerTradeNo(),
                        chargeResult.paidAmountMinor(),
                        chargeResult.currency(),
                        chargeResult.paidAt(),
                        "TRADE_SUCCESS",
                        sub.getProviderSubscriptionId(),
                        sub.getProviderCustomerId(),
                        null,
                        null,
                        null);
                settleOrderFromCharge(initialOrder.getOrderNo(), PaymentProviderType.ALIPAY, queryResult,
                        new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(
                                sub.getProviderSubscriptionId(), sub.getProviderCustomerId(), null, null));
                recordRenewalMetric("ALIPAY", "initial_paid");
            }
            case FAILED_PAYMENT, UNBOUND_ON_PROVIDER -> {
                BillingOrderStatus curStatus = BillingOrderStatus.fromCode(initialOrder.getStatus());
                boolean closed = true;
                if (curStatus == BillingOrderStatus.INIT || curStatus == BillingOrderStatus.PENDING) {
                    BillingOrderTxService.MarkClosedResult closedResult = orderTxService.markClosedWithResultTx(
                            initialOrder.getOrderNo(), curStatus, initialOrder.getVersion(),
                            BillingOrderStatus.FAILED, chargeResult.failureCode(), null);
                    closed = closedResult != null && closedResult.transitioned();
                }
                if (closed) {
                    List<String> unbind = subscriptionTxService.markSignFailedIfPendingTx(
                            sub.getSubscriptionNo(), BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED);
                    remoteUnbindExecutor.executeUnbindAll(unbind);
                }
                recordRenewalMetric("ALIPAY", "initial_failed_unbound");
            }
            case UNKNOWN_PENDING_QUERY -> {
                // 超时或 10003 处理中：保留首单在途态，由 BillingOrderCompensationJob 先查单闭环。
                recordRenewalMetric("ALIPAY", "initial_unknown");
                log.warn("alipay_initial_charge_unknown subNo={} orderNo={} code={}",
                        sub.getSubscriptionNo(), initialOrder.getOrderNo(), chargeResult.failureCode());
            }
        }
    }

    /**
     * 处理 Stripe {@code invoice.paid(billing_reason=subscription_cycle)} Webhook 回调。
     */
    public void handleStripeRenewalPaidWebhook(GatewayWebhookEvent event) {
        GatewaySubscriptionWebhookData subData = event.subscriptionData();
        if (subData == null) {
            return;
        }
        BillingSubscriptionTxService.StripeCycleOrderResult created =
                subscriptionTxService.recordStripeCyclePaidOrderTx(
                        subData.subscriptionNo(),
                        subData.providerSubscriptionId(),
                        subData.providerInvoiceId(),
                        event.providerTradeNo(),
                        event.paidAmountMinor(),
                        event.currency(),
                        event.paidAt());
        if (created.outcome() == BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.STOPPED_NEEDS_UNBIND) {
            if (created.unbindSubscriptionNo() != null) {
                remoteUnbindExecutor.executeUnbindBySubscriptionNo(created.unbindSubscriptionNo());
            }
            // B-03：已停用订阅收到迟到扣款时同步触发原路退款，严禁静默吞钱。
            if (created.refundId() != null) {
                refundCoordinator.executeRefundIfEnabled(created.refundId());
            }
            return;
        }
        if (created.outcome() == BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.READY_FOR_FULFILLMENT) {
            fulfillmentCoordinator.fulfillPaidOrder(
                    created.order(), null,
                    new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(
                            subData.providerSubscriptionId(), subData.providerCustomerId(),
                            subData.periodStart(), subData.periodEnd()));
            recordRenewalMetric("STRIPE", "cycle_paid");
        }
    }

    /**
     * 处理 Stripe {@code invoice.payment_failed(billing_reason=subscription_cycle)} Webhook 回调：
     * 首次失败进入 72h 宽限期、同步 {@code plan_grace_until} 并向全体管理员双发邮件+短信预警；重复同发票回调幂等忽略。
     */
    public void handleStripeRenewalFailedWebhook(GatewayWebhookEvent event) {
        GatewaySubscriptionWebhookData subData = event.subscriptionData();
        if (subData == null) {
            return;
        }
        BillingSubscriptionTxService.FailureTransitionResult result =
                subscriptionTxService.recordPaymentFailureTx(
                        PaymentProviderType.STRIPE,
                        subData.subscriptionNo(),
                        subData.providerSubscriptionId(),
                        subData.providerInvoiceId(),
                        subData.failureCode(),
                        subData.failureMessage(),
                        true);
        if ((!result.shouldAlert() && !result.replayIdempotentSync()) || result.subscription() == null) {
            return;
        }
        if (result.shouldSyncTenantGrace()) {
            try {
                tenantFulfillmentPort.updatePlanGraceUntil(result.subscription().getTenantId(), result.graceUntil());
            } catch (RuntimeException ex) {
                log.warn("stripe_renewal_failed_sync_grace_error tenantId={}",
                        result.subscription().getTenantId(), ex);
            }
        }
        noticeService.dispatchPaymentFailedAlerts(
                result.subscription(), result.targetCycleSeq(), result.attemptNo(),
                result.graceUntil(), subData.failureMessage());
        if (result.shouldAlert()) {
            recordRenewalMetric("STRIPE", "cycle_failed_alerted");
        }
    }

    /**
     * 执行单条 Stripe {@code PAST_DUE} 订阅的 12 小时宽限期重试（全天 24 小时运行，不受支付宝夜间窗影响）。
     */
    public void executeStripePastDueRetry(BillingSubscriptionDO sub) {
        if (sub == null || !BillingSubscriptionStatus.PAST_DUE.name().equals(sub.getStatus())) {
            return;
        }
        RecurringPaymentGateway gateway = gatewayRegistry.findRecurringSettlementGateway(PaymentProviderType.STRIPE);
        if (gateway == null) {
            return;
        }
        if (!precheckSubscriptionEligibleForCharge(sub)) {
            return;
        }

        BillingSubscriptionTxService.StripeRetryClaimResult claim =
                subscriptionTxService.claimStripePastDueRetryTx(sub);
        if (claim.outcome() == BillingSubscriptionTxService.StripeRetryClaimResult.Outcome.SKIP) {
            return;
        }
        if (claim.outcome() == BillingSubscriptionTxService.StripeRetryClaimResult.Outcome.EXHAUSTED_NEED_VERIFY) {
            verifyAndFinalizeStripeGraceExhausted(gateway, claim.subscription());
            return;
        }

        BillingSubscriptionDO claimedSub = claim.subscription();
        int attemptNo = claim.claimedAttemptNo();
        String invoiceId = claimedSub.getProviderLatestInvoiceId();
        if (invoiceId == null || invoiceId.isBlank()) {
            // I-12：缺失 providerLatestInvoiceId 时先查 Stripe 订阅补全最新发票或同步状态，严禁直接提前终结宽限期。
            try {
                GatewayAgreementQueryResult agreement = gateway.queryAgreement(
                        claimedSub.getSubscriptionNo(), claimedSub.getProviderSubscriptionId());
                if (agreement.state() == GatewayAgreementQueryResult.AgreementState.CANCELED
                        || agreement.state() == GatewayAgreementQueryResult.AgreementState.NOT_FOUND) {
                    BillingSubscriptionTxService.ProviderSyncResult sync =
                            subscriptionTxService.handleProviderSubscriptionSyncTx(
                                    PaymentProviderType.STRIPE, claimedSub.getSubscriptionNo(),
                                    claimedSub.getProviderSubscriptionId(), true, true, Boolean.FALSE);
                    applyProviderSyncSideEffects(sync);
                    return;
                }
                if (agreement.latestInvoiceId() != null && !agreement.latestInvoiceId().isBlank()) {
                    invoiceId = agreement.latestInvoiceId().trim();
                    subscriptionTxService.fillLatestInvoiceIdIfAbsentTx(claimedSub.getSubscriptionNo(), invoiceId);
                } else {
                    subscriptionTxService.rollbackStripeRetryOnTransientErrorTx(
                            claimedSub.getSubscriptionNo(), attemptNo - 1);
                    return;
                }
            } catch (RuntimeException ex) {
                log.warn("stripe_past_due_backfill_invoice_failed subNo={}", claimedSub.getSubscriptionNo(), ex);
                subscriptionTxService.rollbackStripeRetryOnTransientErrorTx(
                        claimedSub.getSubscriptionNo(), attemptNo - 1);
                return;
            }
        }

        GatewayRecurringChargeCommand cmd = new GatewayRecurringChargeCommand(
                null,
                claimedSub.getSubscriptionNo(),
                claimedSub.getProviderSubscriptionId(),
                invoiceId,
                null,
                BillingCurrency.fromCode(claimedSub.getCurrency()),
                claimedSub.getRecurringAmountMinor(),
                null,
                "inv-pay-" + invoiceId + "-a" + attemptNo);

        GatewayRecurringChargeResult chargeResult = gateway.chargeRecurring(cmd);
        switch (chargeResult.state()) {
            case PAID -> {
                BillingSubscriptionTxService.StripeCycleOrderResult created =
                        subscriptionTxService.recordStripeCyclePaidOrderTx(
                                claimedSub.getSubscriptionNo(),
                                claimedSub.getProviderSubscriptionId(),
                                chargeResult.providerInvoiceId() != null ? chargeResult.providerInvoiceId() : invoiceId,
                                chargeResult.providerTradeNo(),
                                chargeResult.paidAmountMinor(),
                                chargeResult.currency(),
                                chargeResult.paidAt());
                if (created.outcome()
                        == BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.READY_FOR_FULFILLMENT) {
                    fulfillmentCoordinator.fulfillPaidOrder(
                            created.order(), null,
                            new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(
                                    claimedSub.getProviderSubscriptionId(), claimedSub.getProviderCustomerId(),
                                    chargeResult.periodStart(), chargeResult.periodEnd()));
                }
                recordRenewalMetric("STRIPE", "retry_paid");
            }
            case UNBOUND_ON_PROVIDER -> {
                BillingSubscriptionTxService.ProviderSyncResult sync =
                        subscriptionTxService.handleProviderSubscriptionSyncTx(
                                PaymentProviderType.STRIPE, claimedSub.getSubscriptionNo(),
                                claimedSub.getProviderSubscriptionId(), true, null);
                if (sync.shouldClearTenantGrace()) {
                    tenantFulfillmentPort.updatePlanGraceUntil(claimedSub.getTenantId(), null);
                }
                if (sync.outcome() == BillingSubscriptionTxService.ProviderSyncResult.Outcome.UNBOUND_BY_PROVIDER) {
                    noticeService.dispatchSubscriptionUnboundNotice(
                            sync.subscription(), BillingSubscriptionCancelSource.PROVIDER_USER, null);
                }
                recordRenewalMetric("STRIPE", "retry_provider_unbound");
            }
            case FAILED_PAYMENT -> {
                int targetCycleSeq = (claimedSub.getCycleSeq() == null ? 1 : claimedSub.getCycleSeq()) + 1;
                if (claim.lastAttempt()) {
                    // 第 6 次失败先置 EXPIRED（保留 grace_until），BillingSubscriptionNoticeEligibility 放行 EXPIRED 终次预警。
                    if (subscriptionTxService.markGraceExhaustedExpiredTx(
                            claimedSub.getSubscriptionNo(), BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED)) {
                        tenantFulfillmentPort.updatePlanGraceUntil(claimedSub.getTenantId(), null);
                        remoteUnbindExecutor.executeUnbindBySubscriptionNo(claimedSub.getSubscriptionNo());
                    }
                }
                noticeService.dispatchPaymentFailedAlerts(
                        claimedSub, targetCycleSeq, attemptNo,
                        claimedSub.getGraceUntil(), chargeResult.failureMessage());
                recordRenewalMetric("STRIPE", "retry_failed");
            }
            case UNKNOWN_PENDING_QUERY -> {
                // 5xx/限流瞬时异常：回退尝试计数，5 分钟后先查发票核实，绝不误扣有效重试机会。
                subscriptionTxService.rollbackStripeRetryOnTransientErrorTx(
                        claimedSub.getSubscriptionNo(), attemptNo - 1);
                recordRenewalMetric("STRIPE", "retry_transient_rollback");
            }
        }
    }

    /**
     * 执行单条支付宝 {@code ACTIVE} 到点自动代扣或 {@code PAST_DUE} 重试：
     * 宽限期满终结全天 24 小时执行，实际发起支付宝代扣严格限制在 08:00–21:30 白天窗（I-12）。
     */
    public void executeAlipayRenewal(BillingSubscriptionDO sub) {
        if (sub == null) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());
        int nextCycleSeq = (sub.getCycleSeq() == null ? 1 : sub.getCycleSeq()) + 1;
        // 严禁同周期在途并发发起第二笔代扣；在途期间推进 2 分钟退避防 LIMIT 20 队头饥饿（B-13）。
        BillingOrderDO inFlight = orderMapper.selectInFlightCycleOrder(sub.getSubscriptionNo(), nextCycleSeq);
        if (inFlight != null) {
            subscriptionTxService.rescheduleSubscriptionRetryTx(sub.getSubscriptionNo(), now.plusMinutes(2));
            return;
        }

        int currentAttempt = sub.getRenewalAttemptCount() == null ? 0 : sub.getRenewalAttemptCount();
        int maxAttempts = Math.max(1, properties.getAutoRenew().getMaxRetryAttempts());
        if (status == BillingSubscriptionStatus.PAST_DUE
                && BillingSubscriptionSchedulePolicy.isGracePeriodExhausted(
                        currentAttempt, maxAttempts, sub.getGraceUntil(), now)) {
            if (subscriptionTxService.markGraceExhaustedExpiredTx(
                    sub.getSubscriptionNo(), BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED)) {
                clearTenantGraceSafely(sub.getTenantId());
                remoteUnbindExecutor.executeUnbindBySubscriptionNo(sub.getSubscriptionNo());
            }
            recordRenewalMetric("ALIPAY", "grace_exhausted");
            return;
        }

        if (!BillingSubscriptionSchedulePolicy.isWithinAlipayDaytimeWindow(now)) {
            return;
        }
        RecurringPaymentGateway gateway = gatewayRegistry.findRecurringSettlementGateway(PaymentProviderType.ALIPAY);
        if (gateway == null) {
            return;
        }
        if (!precheckSubscriptionEligibleForCharge(sub)) {
            return;
        }

        int nextAttemptNo = status == BillingSubscriptionStatus.PAST_DUE ? currentAttempt + 1 : 1;
        BillingSubscriptionTxService.AlipayCycleInitResult initResult =
                subscriptionTxService.createAlipayCycleInitOrderTx(sub, nextCycleSeq, nextAttemptNo);
        if (initResult.outcome() != BillingSubscriptionTxService.AlipayCycleInitResult.Outcome.CREATED) {
            // B-13：防永久活锁，对已存在的同幂等键订单按当前状态主动收敛或退避延后。
            convergeNonCreatedAlipayCycleInit(sub, initResult, now);
            return;
        }

        BillingOrderDO cycleOrder = initResult.order();
        TenantPlanTier tier = TenantPlanTier.fromCode(sub.getPlanTier());
        String subject = BillingPricingPolicy.buildAutoRenewOrderSubject(
                BillingOrderSource.AUTO_RENEW_CYCLE, BillingOrderType.RENEW, tier, false);

        GatewayRecurringChargeCommand cmd = new GatewayRecurringChargeCommand(
                cycleOrder.getOrderNo(),
                sub.getSubscriptionNo(),
                sub.getProviderSubscriptionId(),
                null,
                subject,
                BillingCurrency.fromCode(cycleOrder.getCurrency()),
                cycleOrder.getAmountMinor(),
                buildNotifyUrl(PaymentProviderType.ALIPAY),
                cycleOrder.getClientRequestId());

        GatewayRecurringChargeResult chargeResult = gateway.chargeRecurring(cmd);
        switch (chargeResult.state()) {
            case PAID -> {
                GatewayOrderQueryResult queryResult = new GatewayOrderQueryResult(
                        GatewayPaymentState.PAID,
                        chargeResult.providerTradeNo(),
                        chargeResult.paidAmountMinor(),
                        chargeResult.currency(),
                        chargeResult.paidAt(),
                        "TRADE_SUCCESS",
                        sub.getProviderSubscriptionId(),
                        sub.getProviderCustomerId(),
                        null,
                        null,
                        null);
                settleOrderFromCharge(cycleOrder.getOrderNo(), PaymentProviderType.ALIPAY, queryResult,
                        new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(
                                sub.getProviderSubscriptionId(), sub.getProviderCustomerId(), null, null));
                recordRenewalMetric("ALIPAY", "cycle_paid");
            }
            case UNBOUND_ON_PROVIDER -> {
                orderTxService.markClosedTx(
                        cycleOrder.getOrderNo(), BillingOrderStatus.INIT, cycleOrder.getVersion(),
                        BillingOrderStatus.FAILED, chargeResult.failureCode(), null);
                BillingSubscriptionTxService.ProviderSyncResult sync =
                        subscriptionTxService.handleProviderSubscriptionSyncTx(
                                PaymentProviderType.ALIPAY, sub.getSubscriptionNo(),
                                sub.getProviderSubscriptionId(), true, null);
                if (sync.shouldClearTenantGrace()) {
                    tenantFulfillmentPort.updatePlanGraceUntil(sub.getTenantId(), null);
                }
                if (sync.outcome() == BillingSubscriptionTxService.ProviderSyncResult.Outcome.UNBOUND_BY_PROVIDER) {
                    noticeService.dispatchSubscriptionUnboundNotice(
                            sync.subscription(), BillingSubscriptionCancelSource.PROVIDER_USER, null);
                }
                recordRenewalMetric("ALIPAY", "cycle_provider_unbound");
            }
            case FAILED_PAYMENT -> {
                orderTxService.markClosedTx(
                        cycleOrder.getOrderNo(), BillingOrderStatus.INIT, cycleOrder.getVersion(),
                        BillingOrderStatus.FAILED, chargeResult.failureCode(), null);
                onAlipayCycleFailureConfirmed(sub.getSubscriptionNo(), chargeResult.failureCode(),
                        chargeResult.failureMessage());
                recordRenewalMetric("ALIPAY", "cycle_failed");
            }
            case UNKNOWN_PENDING_QUERY -> {
                // 超时或处理中：保留 INIT 交 BillingOrderCompensationJob 查单，同时推迟订阅扫描 2 分钟防队头饥饿（B-13）。
                subscriptionTxService.rescheduleSubscriptionRetryTx(sub.getSubscriptionNo(), now.plusMinutes(2));
                recordRenewalMetric("ALIPAY", "cycle_unknown");
                log.warn("alipay_cycle_charge_unknown subNo={} orderNo={} code={}",
                        sub.getSubscriptionNo(), cycleOrder.getOrderNo(), chargeResult.failureCode());
            }
        }
    }

    private void convergeNonCreatedAlipayCycleInit(BillingSubscriptionDO sub,
                                                   BillingSubscriptionTxService.AlipayCycleInitResult initResult,
                                                   LocalDateTime now) {
        if (initResult == null) {
            return;
        }
        if (initResult.outcome() == BillingSubscriptionTxService.AlipayCycleInitResult.Outcome.EXISTING
                && initResult.order() != null) {
            BillingOrderDO existing = initResult.order();
            BillingOrderStatus st = BillingOrderStatus.fromCode(existing.getStatus());
            if (st == BillingOrderStatus.PAID) {
                fulfillmentCoordinator.fulfillPaidOrder(existing, null);
                return;
            }
            if (st == BillingOrderStatus.FULFILLED) {
                List<String> unbind = subscriptionTxService.onOrderFulfilledTx(existing, null,
                        sub.getProviderSubscriptionId(), sub.getProviderCustomerId(), null, null);
                remoteUnbindExecutor.executeUnbindAll(unbind);
                return;
            }
            if (st != null && st.isClosedWithoutPayment()) {
                onAlipayCycleFailureConfirmed(sub.getSubscriptionNo(), existing.getFailureCode(), "支付宝周期扣款已失败关闭");
                return;
            }
            subscriptionTxService.rescheduleSubscriptionRetryTx(sub.getSubscriptionNo(), now.plusMinutes(2));
            return;
        }
        if (initResult.outcome() == BillingSubscriptionTxService.AlipayCycleInitResult.Outcome.IN_FLIGHT_CYCLE_EXISTS) {
            subscriptionTxService.rescheduleSubscriptionRetryTx(sub.getSubscriptionNo(), now.plusMinutes(2));
        }
    }

    /**
     * 补偿查单确认支付宝周期扣款单失败后调用：推进宽限期/重试槽位、同步租户宽限期并发送邮件+短信预警。
     */
    public void onAlipayCycleFailureConfirmed(String subscriptionNo, String failureCode, String failureMessage) {
        if (subscriptionNo == null || subscriptionNo.isBlank()) {
            return;
        }
        BillingSubscriptionTxService.FailureTransitionResult result =
                subscriptionTxService.recordPaymentFailureTx(
                        PaymentProviderType.ALIPAY,
                        subscriptionNo,
                        null,
                        null,
                        failureCode,
                        failureMessage,
                        false);
        if (!result.shouldAlert() || result.subscription() == null) {
            return;
        }
        if (result.shouldSyncTenantGrace()) {
            tenantFulfillmentPort.updatePlanGraceUntil(result.subscription().getTenantId(), result.graceUntil());
        }
        if (result.graceExhausted()) {
            if (subscriptionTxService.markGraceExhaustedExpiredTx(
                    result.subscription().getSubscriptionNo(), BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED)) {
                tenantFulfillmentPort.updatePlanGraceUntil(result.subscription().getTenantId(), null);
                remoteUnbindExecutor.executeUnbindBySubscriptionNo(result.subscription().getSubscriptionNo());
            }
        }
        noticeService.dispatchPaymentFailedAlerts(
                result.subscription(), result.targetCycleSeq(), result.attemptNo(),
                result.graceUntil(), failureMessage);
    }

    /**
     * 定期对账滞留的 {@code PENDING_SIGN} 订阅（防止支付宝漏掉 {@code dut_user_sign} 或首单已关闭遗留僵尸协议）。
     */
    public void reconcilePendingSign(BillingSubscriptionDO sub) {
        if (sub == null || !BillingSubscriptionStatus.PENDING_SIGN.name().equals(sub.getStatus())) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        BillingOrderDO initialOrder = orderMapper.selectByOrderNo(sub.getInitialOrderNo());
        PaymentProviderType provider = PaymentProviderType.fromCode(sub.getProvider());

        if (initialOrder == null) {
            List<String> unbind = subscriptionTxService.markSignFailedIfPendingTx(
                    sub.getSubscriptionNo(), BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED);
            remoteUnbindExecutor.executeUnbindAll(unbind);
            return;
        }

        BillingOrderStatus orderStatus = BillingOrderStatus.fromCode(initialOrder.getStatus());
        if (orderStatus != null && orderStatus.isClosedWithoutPayment()) {
            if (provider == PaymentProviderType.ALIPAY) {
                RecurringPaymentGateway gateway = gatewayRegistry.findRecurringSettlementGateway(provider);
                if (gateway != null) {
                    try {
                        GatewayAgreementQueryResult agreement = gateway.queryAgreement(
                                sub.getSubscriptionNo(), sub.getProviderSubscriptionId());
                        if (agreement.state() == GatewayAgreementQueryResult.AgreementState.ACTIVE
                                && agreement.providerSubscriptionId() != null) {
                            subscriptionMapper.casBindProviderAgreement(
                                    sub.getSubscriptionNo(), sub.getVersion(),
                                    agreement.providerSubscriptionId(), agreement.providerCustomerId());
                        }
                    } catch (RuntimeException ex) {
                        log.warn("alipay_pending_sign_reconcile_query_failed subNo={}", sub.getSubscriptionNo(), ex);
                        subscriptionTxService.reschedulePendingSignTx(sub, now.plusMinutes(2));
                        return;
                    }
                }
            }
            List<String> unbind = subscriptionTxService.markSignFailedIfPendingTx(
                    sub.getSubscriptionNo(), BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED);
            remoteUnbindExecutor.executeUnbindAll(unbind);
            return;
        }

        if (orderStatus == BillingOrderStatus.FULFILLED) {
            String resolvedSubId = sub.getProviderSubscriptionId();
            String resolvedCustId = sub.getProviderCustomerId();
            LocalDateTime periodStart = null;
            LocalDateTime periodEnd = null;
            if (provider == PaymentProviderType.STRIPE && (resolvedSubId == null || resolvedSubId.isBlank())) {
                RecurringPaymentGateway gateway = gatewayRegistry.findRecurringSettlementGateway(provider);
                if (gateway != null && initialOrder.getProviderSessionId() != null) {
                    try {
                        GatewayOrderQueryResult queried = gateway.queryOrder(
                                initialOrder.getOrderNo(), initialOrder.getProviderSessionId(),
                                initialOrder.getProviderTradeNo());
                        if (queried != null) {
                            resolvedSubId = queried.providerSubscriptionId();
                            resolvedCustId = queried.providerCustomerId();
                            periodStart = queried.periodStart();
                            periodEnd = queried.periodEnd();
                        }
                    } catch (RuntimeException ex) {
                        log.warn("stripe_pending_sign_fulfilled_enrich_failed subNo={}", sub.getSubscriptionNo(), ex);
                        subscriptionTxService.reschedulePendingSignTx(sub, now.plusMinutes(2));
                        return;
                    }
                }
            }
            List<String> unbind = subscriptionTxService.onOrderFulfilledTx(initialOrder, null,
                    resolvedSubId, resolvedCustId, periodStart, periodEnd);
            remoteUnbindExecutor.executeUnbindAll(unbind);
            return;
        }

        // 首单仍为 PENDING/INIT：仅对支付宝主动查协议兜底漏掉的 dut_user_sign 回调；
        // B-07：若 provider_subscription_id 已非空说明首扣已触发过，必须改走 queryOrder 对账严禁重复发起首扣。
        if (provider == PaymentProviderType.ALIPAY) {
            RecurringPaymentGateway gateway = gatewayRegistry.findRecurringSettlementGateway(provider);
            if (gateway != null) {
                if (sub.getProviderSubscriptionId() != null && !sub.getProviderSubscriptionId().isBlank()) {
                    try {
                        GatewayOrderQueryResult orderQuery = gateway.queryOrder(
                                initialOrder.getOrderNo(), initialOrder.getProviderSessionId(),
                                initialOrder.getProviderTradeNo());
                        if (orderQuery != null && orderQuery.state() == GatewayPaymentState.PAID) {
                            settleOrderFromCharge(initialOrder.getOrderNo(), PaymentProviderType.ALIPAY, orderQuery,
                                    new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(
                                            sub.getProviderSubscriptionId(), sub.getProviderCustomerId(), null, null));
                            return;
                        }
                    } catch (RuntimeException ex) {
                        log.warn("alipay_pending_sign_order_reconcile_failed subNo={} orderNo={}",
                                sub.getSubscriptionNo(), initialOrder.getOrderNo(), ex);
                    }
                    subscriptionTxService.reschedulePendingSignTx(sub, now.plusMinutes(2));
                    return;
                }
                try {
                    GatewayAgreementQueryResult agreement = gateway.queryAgreement(
                            sub.getSubscriptionNo(), sub.getProviderSubscriptionId());
                    if (agreement.state() == GatewayAgreementQueryResult.AgreementState.ACTIVE
                            && agreement.providerSubscriptionId() != null) {
                        handleAlipaySignedAndInitialCharge(
                                sub.getSubscriptionNo(),
                                agreement.providerSubscriptionId(),
                                agreement.providerCustomerId());
                        return;
                    }
                } catch (RuntimeException ex) {
                    log.warn("alipay_pending_sign_poll_failed subNo={}", sub.getSubscriptionNo(), ex);
                }
            }
        }
        subscriptionTxService.reschedulePendingSignTx(sub, now.plusMinutes(2));
    }

    private void verifyAndFinalizeStripeGraceExhausted(RecurringPaymentGateway gateway, BillingSubscriptionDO sub) {
        String invoiceId = sub.getProviderLatestInvoiceId();
        if (invoiceId != null && !invoiceId.isBlank()) {
            try {
                GatewayInvoiceQueryResult queried = gateway.queryInvoice(invoiceId);
                if (queried.state() == GatewayInvoiceQueryResult.InvoiceState.PAID) {
                    BillingSubscriptionTxService.StripeCycleOrderResult created =
                            subscriptionTxService.recordStripeCyclePaidOrderTx(
                                    sub.getSubscriptionNo(),
                                    sub.getProviderSubscriptionId(),
                                    invoiceId,
                                    queried.providerTradeNo(),
                                    queried.paidAmountMinor(),
                                    queried.currency(),
                                    queried.paidAt());
                    if (created.outcome()
                            == BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.READY_FOR_FULFILLMENT) {
                        fulfillmentCoordinator.fulfillPaidOrder(
                                created.order(), null,
                                new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(
                                        sub.getProviderSubscriptionId(), sub.getProviderCustomerId(),
                                        queried.periodStart(), queried.periodEnd()));
                    }
                    return;
                }
            } catch (RuntimeException ex) {
                log.warn("stripe_grace_exhausted_invoice_verify_failed subNo={} invoiceId={}",
                        sub.getSubscriptionNo(), invoiceId, ex);
                subscriptionTxService.rescheduleSubscriptionRetryTx(
                        sub.getSubscriptionNo(), LocalDateTime.now(clock).plusMinutes(5));
                return;
            }
        }
        if (subscriptionTxService.markGraceExhaustedExpiredTx(
                sub.getSubscriptionNo(), BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED)) {
            clearTenantGraceSafely(sub.getTenantId());
            remoteUnbindExecutor.executeUnbindBySubscriptionNo(sub.getSubscriptionNo());
            recordRenewalMetric("STRIPE", "grace_exhausted");
        }
    }

    /** 扣款前实时核验租户启用、签约人仍为有效管理员、当前套餐档位一致；不满足时自动冻结解绑。 */
    private boolean precheckSubscriptionEligibleForCharge(BillingSubscriptionDO sub) {
        TenantAccessPort.TenantSnapshot tenant = tenantMembership.findTenant(sub.getTenantId(), true).orElse(null);
        if (tenant == null) {
            freezeAndUnbind(sub, BillingSubscriptionCancelSource.TENANT_CLOSED, false, false);
            return false;
        }
        String role = tenantMembership.recipientRole(sub.getTenantId(), sub.getSubscriberUserId());
        if (role == null || !ADMIN_ROLES.contains(role)) {
            freezeAndUnbind(sub, BillingSubscriptionCancelSource.SUBSCRIBER_LEFT, false, true);
            return false;
        }
        TenantPlanTier expectedTier = TenantPlanTier.fromCode(sub.getPlanTier());
        if (expectedTier != null && tenant.planTier() != expectedTier) {
            freezeAndUnbind(sub, BillingSubscriptionCancelSource.PLAN_UPGRADED, true, false);
            return false;
        }
        return true;
    }

    private void freezeAndUnbind(BillingSubscriptionDO sub,
                                 BillingSubscriptionCancelSource source,
                                 boolean replace,
                                 boolean notifyRemainingAdmins) {
        // I-02：使用独立事务入口保证 Outbox MANDATORY 事务上下文有效；I-04：事务后副作用逐项隔离异常。
        List<BillingSubscriptionTxService.FrozenSubscription> frozen =
                subscriptionTxService.freezeSubscriptionsInNewTx(List.of(sub), source, replace, true);
        for (BillingSubscriptionTxService.FrozenSubscription item : frozen) {
            if (item.wasPastDue()) {
                clearTenantGraceSafely(item.subscription().getTenantId());
            }
            if (item.needsRemoteUnbind()) {
                try {
                    remoteUnbindExecutor.executeUnbindBySubscriptionNo(item.subscription().getSubscriptionNo());
                } catch (RuntimeException ex) {
                    log.warn("billing_precheck_remote_unbind_failed subNo={}",
                            item.subscription().getSubscriptionNo(), ex);
                }
            }
            if (notifyRemainingAdmins) {
                try {
                    noticeService.dispatchSubscriptionUnboundNotice(
                            item.subscription(), source, item.subscription().getSubscriberUserId());
                } catch (RuntimeException ex) {
                    log.warn("billing_precheck_unbound_notice_failed subNo={}",
                            item.subscription().getSubscriptionNo(), ex);
                }
            }
        }
    }

    private void applyProviderSyncSideEffects(BillingSubscriptionTxService.ProviderSyncResult sync) {
        if (sync == null || sync.subscription() == null) {
            return;
        }
        if (sync.shouldClearTenantGrace()) {
            clearTenantGraceSafely(sync.subscription().getTenantId());
        }
        if (sync.outcome() == BillingSubscriptionTxService.ProviderSyncResult.Outcome.UNBOUND_BY_PROVIDER) {
            try {
                noticeService.dispatchSubscriptionUnboundNotice(
                        sync.subscription(), BillingSubscriptionCancelSource.PROVIDER_USER, null);
            } catch (RuntimeException ex) {
                log.warn("billing_renewal_unbound_notice_failed subNo={}",
                        sync.subscription().getSubscriptionNo(), ex);
            }
        }
    }

    private void clearTenantGraceSafely(Long tenantId) {
        try {
            tenantFulfillmentPort.updatePlanGraceUntil(tenantId, null);
        } catch (RuntimeException ex) {
            log.warn("billing_renewal_clear_grace_failed tenantId={}", tenantId, ex);
        }
    }

    private void settleOrderFromCharge(String orderNo,
                                       PaymentProviderType provider,
                                       GatewayOrderQueryResult queryResult,
                                       BillingFulfillmentCoordinator.SubscriptionFulfillmentContext ctx) {
        BillingOrderTxService.PaymentApplyResult applied =
                orderTxService.applySyncPaidTx(orderNo, provider, queryResult);
        if (applied.unbindSubscriptionNo() != null) {
            remoteUnbindExecutor.executeUnbindBySubscriptionNo(applied.unbindSubscriptionNo());
        }
        if (applied.outcome() == BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT) {
            fulfillmentCoordinator.fulfillPaidOrder(applied.order(), null, ctx);
        } else if (applied.outcome() == BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED
                && applied.refundId() != null) {
            refundCoordinator.executeRefundIfEnabled(applied.refundId());
        }
    }

    private String buildNotifyUrl(PaymentProviderType provider) {
        String notifyBase = BillingProperties.normalizeHttpBaseUrl(
                properties.getNotifyBaseUrl(), "verse.billing.notify-base-url");
        return notifyBase + "/api/v1/billing/webhooks/" + provider.pathKey();
    }

    private void recordRenewalMetric(String provider, String outcome) {
        meterRegistry.counter("verse.billing.subscription.renewal.total",
                "provider", provider,
                "outcome", outcome).increment();
    }
}
