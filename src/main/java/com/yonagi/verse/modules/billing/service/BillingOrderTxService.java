package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingCycle;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingOrderNoGenerator;
import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingRefundNoGenerator;
import com.yonagi.verse.modules.billing.domain.BillingRefundStatus;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionNoGenerator;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionSchedulePolicy;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingWebhookEventDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingPromoUsageMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingWebhookEventMapper;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;

/**
 * 支付订单独立数据库事务协作服务（集中承载 TX-A / TX-B / TX1 / TX3，彻底杜绝同类自调用事务失效）。
 */
@Slf4j
@Service
public class BillingOrderTxService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String TENANT_TYPE_PERSONAL = "PERSONAL";
    private static final String EVENT_RECEIVED = "RECEIVED";
    private static final String EVENT_PROCESSED = "PROCESSED";
    private static final String EVENT_IGNORED = "IGNORED";
    private static final int MAX_ORDER_NO_RETRIES = 3;
    private static final int MAX_REFUND_CAS_RETRIES = 2;
    private static final long[] RETRY_BACKOFF_SECONDS = {30L, 60L, 120L, 300L, 900L, 1800L};
    private static final long[] POST_CLOSE_PROBE_SECONDS = {60L, 300L, 900L};
    private static final String REASON_DUPLICATE_TRADE = "DUPLICATE_PROVIDER_TRADE_NO";

    private final TenantAccessPort tenantAccess;
    private final BillingOrderMapper orderMapper;
    private final BillingWebhookEventMapper webhookEventMapper;
    private final BillingRefundMapper refundMapper;
    private final BillingProperties properties;
    private final MeterRegistry meterRegistry;
    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingPromoUsageMapper promoUsageMapper;
    private final TenantPlanFulfillmentPort tenantFulfillmentPort;
    private final UserDirectoryPort userDirectory;
    private final Clock clock = Clock.system(SHANGHAI);

    @Autowired
    public BillingOrderTxService(TenantAccessPort tenantAccess,
                                 BillingOrderMapper orderMapper,
                                 BillingWebhookEventMapper webhookEventMapper,
                                 BillingRefundMapper refundMapper,
                                 BillingProperties properties,
                                 MeterRegistry meterRegistry,
                                 BillingSubscriptionMapper subscriptionMapper,
                                 BillingPromoUsageMapper promoUsageMapper,
                                 TenantPlanFulfillmentPort tenantFulfillmentPort,
                                 UserDirectoryPort userDirectory) {
        this.tenantAccess = tenantAccess;
        this.orderMapper = orderMapper;
        this.webhookEventMapper = webhookEventMapper;
        this.refundMapper = refundMapper;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.subscriptionMapper = subscriptionMapper;
        this.promoUsageMapper = promoUsageMapper;
        this.tenantFulfillmentPort = tenantFulfillmentPort;
        this.userDirectory = userDirectory;
    }

    /** 兼容既有 6 参单测构造器。 */
    public BillingOrderTxService(TenantAccessPort tenantAccess,
                                 BillingOrderMapper orderMapper,
                                 BillingWebhookEventMapper webhookEventMapper,
                                 BillingRefundMapper refundMapper,
                                 BillingProperties properties,
                                 MeterRegistry meterRegistry) {
        this(tenantAccess, orderMapper, webhookEventMapper, refundMapper, properties, meterRegistry,
                null, null, null, null);
    }

    /** 兼容既有单次支付 9 参入口（默认 {@code autoRenew = false}）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public CreateInitResult createInitOrderTx(UserContext actor,
                                              Long tenantId,
                                              BillingOrderType orderType,
                                              TenantPlanTier targetPlan,
                                              BillingCycle billingCycle,
                                              PaymentProviderType provider,
                                              BillingCurrency currency,
                                              Long expectedPlanVersion,
                                              String clientRequestId) {
        return createInitOrderTx(actor, tenantId, orderType, targetPlan, billingCycle, provider,
                currency, expectedPlanVersion, clientRequestId, false);
    }

    /**
     * TX-A：校验团队管理员权限、先判客户端幂等、再校版本/订阅互斥/7天续费窗/88折资格、落库 INIT（及可选 PENDING_SIGN 订阅）。
     * 严格维持全局锁序：{@code t_tenant (FOR SHARE) -> t_user (FOR SHARE) -> insert t_billing_order & t_billing_subscription}。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public CreateInitResult createInitOrderTx(UserContext actor,
                                              Long tenantId,
                                              BillingOrderType orderType,
                                              TenantPlanTier targetPlan,
                                              BillingCycle billingCycle,
                                              PaymentProviderType provider,
                                              BillingCurrency currency,
                                              Long expectedPlanVersion,
                                              String clientRequestId,
                                              boolean autoRenew) {
        TenantAccessPort.TenantSnapshot tenant = tenantAccess.requireContext(actor, tenantId);
        tenantAccess.requireAdmin(actor.getUserId(), tenantId);
        if (TENANT_TYPE_PERSONAL.equals(tenant.type())) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_PERSONAL_UPGRADE_FORBIDDEN);
        }

        if (autoRenew && billingCycle != BillingCycle.MONTHLY) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_AUTO_RENEW_CYCLE_UNSUPPORTED);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        BillingOrderSource expectedSource = autoRenew
                ? BillingOrderSource.AUTO_RENEW_INITIAL : BillingOrderSource.MANUAL;

        // 1. 先按 uk_tenant_client_req 判客户端幂等（防止已终态重放误报版本冲突）。
        BillingOrderDO existing = orderMapper.selectByTenantAndClientRequestId(tenantId, clientRequestId);
        if (existing != null) {
            return handleExistingIdempotentOrder(
                    existing, orderType, expectedSource, targetPlan, billingCycle, provider, expectedPlanVersion, now);
        }

        // 2. 自动续费路径按全局锁序先加 t_tenant (FOR SHARE) 再复核管理员权限并加 t_user (FOR SHARE)，阻止并发降权/注销/关租户竞态。
        if (autoRenew) {
            tenant = tenantAccess.lockActiveTenantForShare(tenantId);
            tenantAccess.requireAdmin(actor.getUserId(), tenantId);
            if (userDirectory != null && userDirectory.lockActiveUserForShare(actor.getUserId()).isEmpty()) {
                throw new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
            }
        }

        // 3. 校验租户实时方案版本与升级/续费资格。
        long currentVersion = tenant.planVersion() == null ? 0L : tenant.planVersion();
        if (!Objects.equals(currentVersion, expectedPlanVersion)) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_VERSION_CONFLICT);
        }
        TenantPlanTier currentPlan = tenant.planTier();
        if (orderType == BillingOrderType.UPGRADE && !targetPlan.isHigherThan(currentPlan)) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_TRANSITION_INVALID);
        }
        if (orderType == BillingOrderType.RENEW
                && (currentPlan == TenantPlanTier.FREE || targetPlan != currentPlan)) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_RENEW_PLAN_MISMATCH);
        }

        // 4. 校验自动续费订阅互斥与续费 7 天提前窗。
        BillingSubscriptionDO activeSub = subscriptionMapper == null
                ? null : subscriptionMapper.selectActiveByTenant(tenantId);
        if (autoRenew) {
            if (activeSub != null && targetPlan.name().equals(activeSub.getPlanTier())) {
                throw new ClientException(BillingErrorCodeEnum.BILLING_SUBSCRIPTION_ALREADY_ACTIVE);
            }
            if (orderType == BillingOrderType.RENEW && tenantFulfillmentPort != null) {
                LocalDateTime currentExpireAt = tenantFulfillmentPort.findPlanExpireAt(tenantId);
                int earlyWindowDays = properties.getAutoRenew().getRenewEarlyWindowDays();
                if (!BillingSubscriptionSchedulePolicy.isWithinAutoRenewEarlyWindow(
                        currentExpireAt, now, earlyWindowDays)) {
                    throw new ClientException(BillingErrorCodeEnum.BILLING_AUTO_RENEW_RENEW_TOO_EARLY);
                }
            }
        } else if (orderType == BillingOrderType.RENEW
                && activeSub != null
                && BillingSubscriptionStatus.ACTIVE.name().equals(activeSub.getStatus())) {
            // ACTIVE 自动续费生效期间，禁止发起任何单次手工续费（无论按月还是按年）；PAST_DUE 允许手工续费替代。
            throw new ClientException(BillingErrorCodeEnum.BILLING_MANUAL_RENEW_BLOCKED_BY_AUTO_RENEW);
        }

        // 5. 计算应付金额与首月 88 折资格（每团队租户每套餐档位限 1 次，以 t_billing_promo_usage 核销为准）。
        long originalAmountMinor = BillingPricingPolicy.resolveAmountMinor(targetPlan, billingCycle, currency);
        long amountMinor = originalAmountMinor;
        String discountCode = null;
        boolean firstMonthDiscounted = false;
        if (autoRenew) {
            boolean eligible = promoUsageMapper == null
                    || promoUsageMapper.countByTenantTierPromo(
                    tenantId, targetPlan.name(), BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88) == 0;
            if (eligible) {
                amountMinor = BillingPricingPolicy.resolveFirstMonthAutoRenewMinor(targetPlan, currency);
                discountCode = BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88;
                firstMonthDiscounted = true;
            }
        }

        String reusableCustomerId = autoRenew && subscriptionMapper != null
                ? subscriptionMapper.selectLatestCustomerIdByTenantAndSubscriber(
                tenantId, actor.getUserId(), provider.name())
                : null;
        LocalDateTime expiresAt = now.plusMinutes(Math.max(1, properties.getOrderExpireMinutes()));
        LocalDateTime initNextRetryAt = now.plusSeconds(
                Math.max(30L, properties.getCompensation().getInitUnknownGraceSeconds()));

        for (int attempt = 0; attempt < MAX_ORDER_NO_RETRIES; attempt++) {
            String subscriptionNo = autoRenew ? BillingSubscriptionNoGenerator.nextSubscriptionNo(clock) : null;
            BillingOrderDO order = new BillingOrderDO();
            order.setOrderNo(BillingOrderNoGenerator.nextOrderNo(clock));
            order.setTenantId(tenantId);
            order.setOperatorId(actor.getUserId());
            order.setClientRequestId(clientRequestId);
            order.setOrderType(orderType.name());
            order.setOrderSource(expectedSource.name());
            order.setSubscriptionNo(subscriptionNo);
            order.setCycleSeq(autoRenew ? 1 : null);
            order.setFromPlanTier(currentPlan.name());
            order.setTargetPlanTier(targetPlan.name());
            order.setBillingCycle(billingCycle.name());
            order.setExpectedPlanVersion(expectedPlanVersion);
            order.setProvider(provider.name());
            order.setCurrency(currency.name());
            order.setAmountMinor(amountMinor);
            order.setOriginalAmountMinor(originalAmountMinor);
            order.setDiscountCode(discountCode);
            order.setStatus(BillingOrderStatus.INIT.name());
            order.setExpiresAt(expiresAt);
            order.setRetryCount(0);
            order.setNextRetryAt(initNextRetryAt);
            order.setVersion(0L);
            order.setCreateTime(now);
            order.setUpdateTime(now);
            try {
                orderMapper.insert(order);
            } catch (DuplicateKeyException ex) {
                BillingOrderDO sameClient = orderMapper.selectByTenantAndClientRequestId(tenantId, clientRequestId);
                if (sameClient != null) {
                    return handleExistingIdempotentOrder(
                            sameClient, orderType, expectedSource, targetPlan, billingCycle,
                            provider, expectedPlanVersion, now);
                }
                BillingOrderDO active = orderMapper.selectActiveByTenant(tenantId);
                if (active != null) {
                    if (BillingOrderSource.AUTO_RENEW_CYCLE.name().equals(active.getOrderSource())) {
                        throw new ClientException(BillingErrorCodeEnum.BILLING_AUTO_RENEW_IN_PROGRESS);
                    }
                    throw new ClientException(BillingErrorCodeEnum.BILLING_PENDING_ORDER_EXISTS);
                }
                // 极小概率 order_no 碰撞，重试生成单号。
                if (attempt == MAX_ORDER_NO_RETRIES - 1) {
                    throw new ServerException("创建支付订单号冲突，请稍后重试", ex,
                            BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
                }
                continue;
            }
            // insertPendingSubscription 位于 orderMapper.insert 的 catch 之外：若发生任何唯一键异常直接抛出回滚整事务，杜绝孤儿 INIT 单。
            BillingSubscriptionDO createdSub = null;
            if (autoRenew && subscriptionMapper != null) {
                try {
                    createdSub = insertPendingSubscription(
                            subscriptionNo, order, provider, originalAmountMinor, firstMonthDiscounted,
                            reusableCustomerId, now);
                } catch (DuplicateKeyException ex) {
                    throw new ServerException("创建自动续费订阅记录冲突，请重试", ex,
                            BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
                }
            }
            return new CreateInitResult(order, true, createdSub, reusableCustomerId);
        }
        throw new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
    }

    private BillingSubscriptionDO insertPendingSubscription(String subscriptionNo,
                                                            BillingOrderDO initialOrder,
                                                            PaymentProviderType provider,
                                                            long recurringAmountMinor,
                                                            boolean firstMonthDiscounted,
                                                            String reusableCustomerId,
                                                            LocalDateTime now) {
        BillingSubscriptionDO sub = new BillingSubscriptionDO();
        sub.setSubscriptionNo(subscriptionNo);
        sub.setTenantId(initialOrder.getTenantId());
        sub.setSubscriberUserId(initialOrder.getOperatorId());
        sub.setProvider(provider.name());
        sub.setCurrency(initialOrder.getCurrency());
        sub.setPlanTier(initialOrder.getTargetPlanTier());
        sub.setBillingCycle(BillingCycle.MONTHLY.name());
        sub.setRecurringAmountMinor(recurringAmountMinor);
        sub.setFirstMonthDiscounted(firstMonthDiscounted ? 1 : 0);
        sub.setStatus(BillingSubscriptionStatus.PENDING_SIGN.name());
        sub.setProviderCustomerId(reusableCustomerId);
        sub.setBillingAnchorDay(BillingSubscriptionSchedulePolicy.resolveAnchorDay(provider, now.toLocalDate()));
        sub.setCycleSeq(1);
        sub.setRenewalAttemptCount(0);
        sub.setNextRetryAt(now.plusMinutes(2));
        sub.setPendingRemoteUnbind(0);
        sub.setRemoteUnbindRetryCount(0);
        sub.setInitialOrderNo(initialOrder.getOrderNo());
        sub.setVersion(0L);
        sub.setCreateTime(now);
        sub.setUpdateTime(now);
        subscriptionMapper.insert(sub);
        return sub;
    }

    /** TX-B（成功）：将 INIT 推进为 PENDING 并写入收银台会话载荷。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BillingOrderDO markPendingTx(String orderNo,
                                        Long expectedVersion,
                                        String providerSessionId,
                                        CheckoutType checkoutType,
                                        String checkoutPayload,
                                        LocalDateTime expiresAt) {
        orderMapper.casMarkPending(
                orderNo, expectedVersion, blankToNull(providerSessionId),
                checkoutType.name(), checkoutPayload, expiresAt);
        return orderMapper.selectByOrderNo(orderNo);
    }

    /** TX-B（明确拒单）：将 INIT 置为 FAILED 释放活跃单占位。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BillingOrderDO markInitFailedTx(String orderNo, Long expectedVersion, String failureCode) {
        LocalDateTime now = LocalDateTime.now(clock);
        orderMapper.casMarkClosed(
                orderNo, BillingOrderStatus.INIT.name(), expectedVersion,
                BillingOrderStatus.FAILED.name(), truncate(failureCode, 64), now, null);
        return orderMapper.selectByOrderNo(orderNo);
    }

    /** 将非订单类订阅回调事件标记为 PROCESSED。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void markWebhookEventProcessedTx(Long eventId, String orderNo, String note) {
        if (eventId == null) {
            return;
        }
        webhookEventMapper.updateProcessStatus(eventId, EVENT_PROCESSED, orderNo, truncate(note, 64),
                LocalDateTime.now(clock));
    }

    /**
     * TX1（Webhook 路径）：同事务落库回调事件并核验金额/币种/流水号推进订单入账；
     * 若为订阅协议事件（签约、周期续费成功/失败、渠道更新/解约），返回 {@code SUBSCRIPTION_EVENT} 交编排器分流处理。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public WebhookTxResult recordWebhookAndApplyTx(PaymentProviderType provider,
                                                   GatewayWebhookEvent event,
                                                   String payloadDigest) {
        LocalDateTime now = LocalDateTime.now(clock);
        String incomingTradeNo = blankToNull(event.providerTradeNo());

        BillingWebhookEventDO eventRow = upsertOrLoadWebhookEvent(provider, event, payloadDigest, incomingTradeNo, now);

        if (isSubscriptionProtocolAction(event.action())) {
            if (EVENT_PROCESSED.equals(eventRow.getProcessStatus())
                    || EVENT_IGNORED.equals(eventRow.getProcessStatus())) {
                return WebhookTxResult.duplicateDone(eventRow.getId(), null);
            }
            return WebhookTxResult.subscriptionEvent(eventRow.getId());
        }

        BillingOrderDO order = locateOrder(provider, event.orderNo(), event.providerSessionId());

        // 若该回调事件此前已处理完且订单已终态或进入退款流转，直接幂等返回避免重复触发同步退款外呼。
        if ((EVENT_PROCESSED.equals(eventRow.getProcessStatus()) || EVENT_IGNORED.equals(eventRow.getProcessStatus()))
                && (order == null || isWebhookSettledStatus(order.getStatus()))) {
            return WebhookTxResult.duplicateDone(eventRow.getId(), order);
        }

        if (order == null) {
            webhookEventMapper.updateProcessStatus(
                    eventRow.getId(), EVENT_IGNORED, event.orderNo(), "ORDER_NOT_FOUND", now);
            return WebhookTxResult.ignored(eventRow.getId(), null);
        }

        if (event.action() == GatewayWebhookAction.IGNORED) {
            webhookEventMapper.updateProcessStatus(eventRow.getId(), EVENT_IGNORED, order.getOrderNo(), null, now);
            return WebhookTxResult.ignored(eventRow.getId(), order);
        }

        if (event.action() == GatewayWebhookAction.APPROVED_READY_TO_CAPTURE) {
            BillingOrderStatus status = BillingOrderStatus.fromCode(order.getStatus());
            if (status == null || !status.isActive() || !order.getExpiresAt().isAfter(now)) {
                webhookEventMapper.updateProcessStatus(
                        eventRow.getId(), EVENT_IGNORED, order.getOrderNo(), "ORDER_NOT_ACTIVE_FOR_CAPTURE", now);
                return WebhookTxResult.ignored(eventRow.getId(), order);
            }
            return WebhookTxResult.needsCapture(eventRow.getId(), order);
        }

        if (event.action() == GatewayWebhookAction.CLOSED) {
            BillingOrderStatus status = BillingOrderStatus.fromCode(order.getStatus());
            boolean closedTransitioned = false;
            if (status == BillingOrderStatus.PENDING || status == BillingOrderStatus.INIT) {
                int updated = orderMapper.casMarkClosed(
                        order.getOrderNo(), status.name(), order.getVersion(),
                        BillingOrderStatus.FAILED.name(), truncate(event.eventType(), 64), now, null);
                closedTransitioned = updated == 1;
                order = orderMapper.selectByOrderNo(order.getOrderNo());
            }
            String unbindSubNo = closedTransitioned
                    ? markPendingSignFailedIfInitialOrder(
                    order, event.subscriptionData() == null ? null : event.subscriptionData().providerSubscriptionId(),
                    BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED, now)
                    : null;
            webhookEventMapper.updateProcessStatus(eventRow.getId(), EVENT_PROCESSED, order.getOrderNo(), null, now);
            return WebhookTxResult.completedNoFulfill(eventRow.getId(), order, unbindSubNo, closedTransitioned);
        }

        // event.action() == PAID
        String incomingProviderSubId = event.subscriptionData() == null
                ? null : blankToNull(event.subscriptionData().providerSubscriptionId());
        String incomingProviderCustomerId = event.subscriptionData() == null
                ? null : blankToNull(event.subscriptionData().providerCustomerId());
        if (event.subscriptionData() != null && blankToNull(event.subscriptionData().providerInvoiceId()) != null) {
            orderMapper.fillProviderInvoiceIdIfAbsent(
                    order.getOrderNo(), event.subscriptionData().providerInvoiceId().trim());
        }
        PaymentApplyResult applied = applyPaidToOrder(
                order, provider, incomingTradeNo, event.paidAmountMinor(), event.currency(), event.paidAt(), now, 0);
        if (applied.outcome() == PaymentApplyOutcome.READY_FOR_FULFILLMENT) {
            // TX1 落库 PAID 同时回写渠道订阅 ID，杜绝 TX2 故障后补偿恢复时丢失 provider_subscription_id 产生僵尸订阅。
            bindProviderAgreementOnOrderPaidInTx(applied.order(), incomingProviderSubId, incomingProviderCustomerId);
            return WebhookTxResult.readyForFulfillment(eventRow.getId(), applied.order());
        }
        String unbindSubNo = null;
        if (applied.outcome() == PaymentApplyOutcome.REFUND_ENQUEUED
                || applied.outcome() == PaymentApplyOutcome.REFUND_REQUIRED) {
            // 迟到付款/金额异常进入退款时同步封杀关联订阅/免密协议（支付宝交易回调无 subscriptionData 时回退本地已绑协议 ID）。
            unbindSubNo = enqueueZombieSubscriptionUnbindIfNeeded(applied.order(), incomingProviderSubId, now);
        }
        webhookEventMapper.updateProcessStatus(
                eventRow.getId(), EVENT_PROCESSED, applied.order().getOrderNo(), applied.reason(), now);
        if (applied.outcome() == PaymentApplyOutcome.REFUND_ENQUEUED
                || applied.outcome() == PaymentApplyOutcome.REFUND_REQUIRED) {
            return WebhookTxResult.refundAction(
                    eventRow.getId(), applied.order(), applied.refundId(), applied.reason(), unbindSubNo);
        }
        return WebhookTxResult.completedNoFulfill(eventRow.getId(), applied.order(), unbindSubNo);
    }

    /** TX1（主动查单/Capture 路径）：核验渠道查单结果并推进订单入账。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public PaymentApplyResult applySyncPaidTx(String orderNo,
                                              PaymentProviderType provider,
                                              GatewayOrderQueryResult queryResult) {
        if (queryResult == null || queryResult.state() != GatewayPaymentState.PAID) {
            BillingOrderDO current = orderMapper.selectByOrderNo(orderNo);
            return new PaymentApplyResult(PaymentApplyOutcome.NOOP, current, null, null);
        }
        BillingOrderDO order = orderMapper.selectByOrderNo(orderNo);
        if (order == null) {
            return new PaymentApplyResult(PaymentApplyOutcome.NOOP, null, null, "ORDER_NOT_FOUND");
        }
        if (blankToNull(queryResult.providerInvoiceId()) != null) {
            orderMapper.fillProviderInvoiceIdIfAbsent(orderNo, queryResult.providerInvoiceId().trim());
        }
        LocalDateTime now = LocalDateTime.now(clock);
        PaymentApplyResult applied = applyPaidToOrder(
                order, provider, blankToNull(queryResult.providerTradeNo()),
                queryResult.paidAmountMinor(), queryResult.currency(), queryResult.paidAt(), now, 0);
        String querySubId = blankToNull(queryResult.providerSubscriptionId());
        String queryCustomerId = blankToNull(queryResult.providerCustomerId());
        if (applied.outcome() == PaymentApplyOutcome.READY_FOR_FULFILLMENT) {
            bindProviderAgreementOnOrderPaidInTx(applied.order(), querySubId, queryCustomerId);
            return applied;
        }
        if (applied.outcome() == PaymentApplyOutcome.REFUND_ENQUEUED
                || applied.outcome() == PaymentApplyOutcome.REFUND_REQUIRED) {
            String unbindSubNo = enqueueZombieSubscriptionUnbindIfNeeded(applied.order(), querySubId, now);
            return new PaymentApplyResult(
                    applied.outcome(), applied.order(), applied.refundId(), applied.reason(), unbindSubNo);
        }
        return applied;
    }

    /** TX3（成功）：将 PAID 推进至 FULFILLED 并完结关联回调事件；CAS 返 0 时回查幂等收口。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BillingOrderDO markFulfilledTx(String orderNo, Long expectedVersion, Long webhookEventId) {
        LocalDateTime now = LocalDateTime.now(clock);
        int updated = orderMapper.casMarkFulfilled(orderNo, expectedVersion, now);
        BillingOrderDO latest = orderMapper.selectByOrderNo(orderNo);
        if (webhookEventId != null && (updated == 1
                || (latest != null && BillingOrderStatus.FULFILLED.name().equals(latest.getStatus())))) {
            webhookEventMapper.updateProcessStatus(webhookEventId, EVENT_PROCESSED, orderNo, null, now);
        }
        return latest;
    }

    /** TX3（永久履约冲突）：推进订单至 REFUNDING / REFUND_REQUIRED 并同事务落库退款任务（CAS 校验 updated==1）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public FulfillConflictTxResult markRefundAfterFulfillConflictTx(String orderNo,
                                                                    Long expectedVersion,
                                                                    String conflictReason,
                                                                    Long webhookEventId) {
        LocalDateTime now = LocalDateTime.now(clock);
        String code = truncate(conflictReason == null ? "FULFILLMENT_CONFLICT" : conflictReason, 64);
        BillingOrderDO current = orderMapper.selectByOrderNo(orderNo);
        if (current == null) {
            return new FulfillConflictTxResult(null, null);
        }
        if (BillingOrderStatus.FULFILLED.name().equals(current.getStatus())) {
            if (webhookEventId != null) {
                webhookEventMapper.updateProcessStatus(webhookEventId, EVENT_PROCESSED, orderNo, null, now);
            }
            return new FulfillConflictTxResult(current, null);
        }

        String tradeNo = blankToNull(current.getProviderTradeNo());
        Long paidAmountMinor = current.getPaidAmountMinor();
        boolean canAutoRefund = properties.getAutoRefund().isEnabled()
                && tradeNo != null && paidAmountMinor != null && paidAmountMinor > 0L;
        String targetOrderStatus = canAutoRefund
                ? BillingOrderStatus.REFUNDING.name()
                : BillingOrderStatus.REFUND_REQUIRED.name();

        int updated = orderMapper.casMarkRefundState(
                orderNo, BillingOrderStatus.PAID.name(), expectedVersion,
                targetOrderStatus, code, null, null, null);
        BillingOrderDO latest = orderMapper.selectByOrderNo(orderNo);
        if (updated != 1) {
            if (latest != null && BillingOrderStatus.FULFILLED.name().equals(latest.getStatus())) {
                if (webhookEventId != null) {
                    webhookEventMapper.updateProcessStatus(webhookEventId, EVENT_PROCESSED, orderNo, null, now);
                }
                return new FulfillConflictTxResult(latest, null);
            }
            BillingRefundDO existingRefund = tradeNo == null
                    ? refundMapper.selectLatestByOrderNo(orderNo)
                    : refundMapper.selectByProviderAndTradeNo(current.getProvider(), tradeNo);
            if (webhookEventId != null) {
                webhookEventMapper.updateProcessStatus(webhookEventId, EVENT_PROCESSED, orderNo, code, now);
            }
            return new FulfillConflictTxResult(latest == null ? current : latest,
                    existingRefund == null ? null : existingRefund.getId());
        }

        Long refundId = null;
        if (tradeNo != null && paidAmountMinor != null && paidAmountMinor > 0L) {
            BillingRefundDO refund = enqueueRefundIdempotently(
                    latest == null ? current : latest, tradeNo, paidAmountMinor, code, canAutoRefund, now);
            refundId = refund == null ? null : refund.getId();
        }
        if (webhookEventId != null) {
            webhookEventMapper.updateProcessStatus(webhookEventId, EVENT_PROCESSED, orderNo, code, now);
        }
        recordRefundRequiredMetric(current.getProvider(), code);
        log.error("billing_order_refund_required orderNo={} tenantId={} provider={} providerTradeNo={} "
                        + "failureCode={} targetStatus={} refundId={}",
                orderNo, current.getTenantId(), current.getProvider(), tradeNo, code, targetOrderStatus, refundId);
        return new FulfillConflictTxResult(latest == null ? current : latest, refundId);
    }

    /** 将 INIT/PENDING 推进至 CANCELED / EXPIRED / FAILED（重置 retry_count=0，可选设置关闭后延迟巡检时间）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BillingOrderDO markClosedTx(String orderNo,
                                       BillingOrderStatus expectedStatus,
                                       Long expectedVersion,
                                       BillingOrderStatus targetStatus,
                                       String failureCode) {
        return markClosedTx(orderNo, expectedStatus, expectedVersion, targetStatus, failureCode, null);
    }

    /** 将 INIT/PENDING 推进至 CANCELED / EXPIRED / FAILED，并可写入关闭后迟到付款巡检时间。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BillingOrderDO markClosedTx(String orderNo,
                                       BillingOrderStatus expectedStatus,
                                       Long expectedVersion,
                                       BillingOrderStatus targetStatus,
                                       String failureCode,
                                       LocalDateTime postCloseProbeAt) {
        return markClosedWithResultTx(orderNo, expectedStatus, expectedVersion, targetStatus, failureCode, postCloseProbeAt)
                .order();
    }

    /** 将 INIT/PENDING 推进至 CANCELED / EXPIRED / FAILED，并返回本次 CAS 是否实际生效，防并发支付误杀订阅。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public MarkClosedResult markClosedWithResultTx(String orderNo,
                                                   BillingOrderStatus expectedStatus,
                                                   Long expectedVersion,
                                                   BillingOrderStatus targetStatus,
                                                   String failureCode,
                                                   LocalDateTime postCloseProbeAt) {
        LocalDateTime now = LocalDateTime.now(clock);
        int updated = orderMapper.casMarkClosed(
                orderNo, expectedStatus.name(), expectedVersion,
                targetStatus.name(), truncate(failureCode, 64), now, postCloseProbeAt);
        BillingOrderDO latest = orderMapper.selectByOrderNo(orderNo);
        return new MarkClosedResult(latest, updated == 1);
    }

    /** 推进已关闭订单的有限阶梯迟到付款巡检时间；超过过期宽限窗或硬截止后置空退出扫描。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void advancePostCloseProbeTx(BillingOrderDO order, boolean gatewayErrored) {
        if (order == null) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        int graceMinutes = Math.max(1, properties.getPostCloseProbe().getGraceAfterExpireMinutes());
        int hardStopHours = Math.max(1, properties.getPostCloseProbe().getHardStopAfterExpireHours());
        LocalDateTime expiresAt = order.getExpiresAt() == null ? now : order.getExpiresAt();
        LocalDateTime finalProbeAt = expiresAt.plusMinutes(graceMinutes);
        LocalDateTime hardStopAt = expiresAt.plusHours(hardStopHours);

        if (now.isAfter(hardStopAt)) {
            orderMapper.casClearNextRetry(order.getOrderNo(), order.getStatus(), order.getVersion());
            log.warn("billing_post_close_probe_hard_stopped orderNo={} status={} expiresAt={}",
                    order.getOrderNo(), order.getStatus(), expiresAt);
            return;
        }
        if (!gatewayErrored && !now.isBefore(finalProbeAt)) {
            orderMapper.casClearNextRetry(order.getOrderNo(), order.getStatus(), order.getVersion());
            return;
        }

        int currentStep = order.getRetryCount() == null ? 0 : order.getRetryCount();
        LocalDateTime nextProbeAt;
        if (gatewayErrored) {
            int backoffIdx = Math.min(Math.max(0, currentStep), RETRY_BACKOFF_SECONDS.length - 1);
            nextProbeAt = now.plusSeconds(RETRY_BACKOFF_SECONDS[backoffIdx]);
        } else if (currentStep < POST_CLOSE_PROBE_SECONDS.length) {
            LocalDateTime stepped = now.plusSeconds(POST_CLOSE_PROBE_SECONDS[currentStep]);
            nextProbeAt = stepped.isAfter(finalProbeAt) ? finalProbeAt : stepped;
        } else {
            nextProbeAt = finalProbeAt;
        }
        orderMapper.casScheduleNextRetry(order.getOrderNo(), order.getStatus(), order.getVersion(), nextProbeAt);
    }

    /** 清空已关闭订单的延迟巡检时间，退出补偿队列。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void clearPostCloseProbeTx(String orderNo, BillingOrderStatus expectedStatus, Long expectedVersion) {
        orderMapper.casClearNextRetry(orderNo, expectedStatus.name(), expectedVersion);
    }

    /** 推进单笔补偿重试计数与指数退避下次重试时间，防止坏单阻塞后续订单。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void scheduleNextRetryTx(String orderNo,
                                    BillingOrderStatus expectedStatus,
                                    Long expectedVersion,
                                    int currentRetryCount) {
        int index = Math.min(Math.max(0, currentRetryCount), RETRY_BACKOFF_SECONDS.length - 1);
        LocalDateTime nextRetryAt = LocalDateTime.now(clock).plusSeconds(RETRY_BACKOFF_SECONDS[index]);
        orderMapper.casScheduleNextRetry(orderNo, expectedStatus.name(), expectedVersion, nextRetryAt);
    }

    private String markPendingSignFailedIfInitialOrder(BillingOrderDO order,
                                                       String providerSubId,
                                                       BillingSubscriptionCancelSource cancelSource,
                                                       LocalDateTime now) {
        if (subscriptionMapper == null || order == null
                || !BillingOrderSource.AUTO_RENEW_INITIAL.name().equals(order.getOrderSource())
                || blankToNull(order.getSubscriptionNo()) == null) {
            return null;
        }
        BillingSubscriptionDO sub = subscriptionMapper.selectBySubscriptionNo(order.getSubscriptionNo());
        if (sub == null || !BillingSubscriptionStatus.PENDING_SIGN.name().equals(sub.getStatus())) {
            return null;
        }
        String resolvedSubId = blankToNull(providerSubId) != null
                ? providerSubId.trim() : blankToNull(sub.getProviderSubscriptionId());
        boolean hasRemote = resolvedSubId != null;
        int updated = subscriptionMapper.casTransitionToStopped(
                sub.getSubscriptionNo(),
                BillingSubscriptionStatus.PENDING_SIGN.name(),
                sub.getVersion(),
                BillingSubscriptionStatus.SIGN_FAILED.name(),
                resolvedSubId,
                cancelSource.name(),
                now,
                hasRemote ? 1 : 0,
                hasRemote ? "IMMEDIATE" : null,
                hasRemote ? now : null);
        return updated == 1 && hasRemote ? sub.getSubscriptionNo() : null;
    }

    private void bindProviderAgreementOnOrderPaidInTx(BillingOrderDO order,
                                                      String providerSubId,
                                                      String providerCustomerId) {
        if (subscriptionMapper == null || order == null || blankToNull(order.getSubscriptionNo()) == null) {
            return;
        }
        if (blankToNull(providerSubId) == null && blankToNull(providerCustomerId) == null) {
            return;
        }
        BillingSubscriptionDO sub = subscriptionMapper.selectBySubscriptionNoForUpdate(order.getSubscriptionNo());
        if (sub == null) {
            sub = subscriptionMapper.selectBySubscriptionNo(order.getSubscriptionNo());
        }
        if (sub == null) {
            return;
        }
        if (blankToNull(sub.getProviderSubscriptionId()) == null && blankToNull(providerSubId) != null
                || blankToNull(sub.getProviderCustomerId()) == null && blankToNull(providerCustomerId) != null) {
            subscriptionMapper.casBindProviderAgreement(
                    sub.getSubscriptionNo(), sub.getVersion(),
                    blankToNull(providerSubId), blankToNull(providerCustomerId));
        }
    }

    private String enqueueZombieSubscriptionUnbindIfNeeded(BillingOrderDO order,
                                                           String providerSubId,
                                                           LocalDateTime now) {
        if (subscriptionMapper == null || order == null || blankToNull(order.getSubscriptionNo()) == null) {
            return null;
        }
        boolean isAutoRenew = BillingOrderSource.AUTO_RENEW_INITIAL.name().equals(order.getOrderSource())
                || BillingOrderSource.AUTO_RENEW_CYCLE.name().equals(order.getOrderSource());
        if (!isAutoRenew) {
            return null;
        }
        BillingSubscriptionDO sub = subscriptionMapper.selectBySubscriptionNoForUpdate(order.getSubscriptionNo());
        if (sub == null) {
            sub = subscriptionMapper.selectBySubscriptionNo(order.getSubscriptionNo());
        }
        if (sub == null) {
            return null;
        }
        String resolvedSubId = blankToNull(providerSubId) != null
                ? providerSubId.trim() : blankToNull(sub.getProviderSubscriptionId());
        if (resolvedSubId == null) {
            return null;
        }
        if (BillingSubscriptionStatus.PENDING_SIGN.name().equals(sub.getStatus())) {
            subscriptionMapper.casTransitionToStopped(
                    sub.getSubscriptionNo(),
                    BillingSubscriptionStatus.PENDING_SIGN.name(),
                    sub.getVersion(),
                    BillingSubscriptionStatus.SIGN_FAILED.name(),
                    resolvedSubId,
                    BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED.name(),
                    now,
                    1,
                    "IMMEDIATE",
                    now);
            return sub.getSubscriptionNo();
        }
        if (BillingSubscriptionStatus.ACTIVE.name().equals(sub.getStatus())
                || BillingSubscriptionStatus.PAST_DUE.name().equals(sub.getStatus())) {
            subscriptionMapper.casTransitionToStopped(
                    sub.getSubscriptionNo(),
                    sub.getStatus(),
                    sub.getVersion(),
                    BillingSubscriptionStatus.EXPIRED.name(),
                    resolvedSubId,
                    BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED.name(),
                    now,
                    1,
                    "IMMEDIATE",
                    now);
            return sub.getSubscriptionNo();
        }
        subscriptionMapper.casEnqueueRemoteUnbind(sub.getSubscriptionNo(), sub.getVersion(), resolvedSubId, now);
        return sub.getSubscriptionNo();
    }

    private CreateInitResult handleExistingIdempotentOrder(BillingOrderDO existing,
                                                           BillingOrderType orderType,
                                                           BillingOrderSource expectedSource,
                                                           TenantPlanTier targetPlan,
                                                           BillingCycle billingCycle,
                                                           PaymentProviderType provider,
                                                           Long expectedPlanVersion,
                                                           LocalDateTime now) {
        String existingSource = existing.getOrderSource() == null
                ? BillingOrderSource.MANUAL.name() : existing.getOrderSource();
        boolean sameRequest = Objects.equals(existing.getOrderType(), orderType.name())
                && Objects.equals(existingSource, expectedSource.name())
                && Objects.equals(existing.getTargetPlanTier(), targetPlan.name())
                && Objects.equals(existing.getBillingCycle(), billingCycle.name())
                && Objects.equals(existing.getProvider(), provider.name())
                && Objects.equals(existing.getExpectedPlanVersion(), expectedPlanVersion);
        if (!sameRequest) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_IDEMPOTENCY_CONFLICT);
        }
        if (BillingOrderStatus.PENDING.name().equals(existing.getStatus())
                && existing.getExpiresAt() != null && !existing.getExpiresAt().isAfter(now)) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_STATE_INVALID);
        }
        return new CreateInitResult(existing, false);
    }

    private BillingWebhookEventDO upsertOrLoadWebhookEvent(PaymentProviderType provider,
                                                           GatewayWebhookEvent event,
                                                           String payloadDigest,
                                                           String incomingTradeNo,
                                                           LocalDateTime now) {
        BillingWebhookEventDO row = new BillingWebhookEventDO();
        row.setProvider(provider.name());
        row.setProviderEventId(event.providerEventId());
        row.setEventType(truncate(event.eventType(), 64));
        row.setOrderNo(blankToNull(event.orderNo()));
        row.setProviderTradeNo(incomingTradeNo);
        row.setProcessStatus(EVENT_RECEIVED);
        row.setPayloadDigest(payloadDigest);
        row.setSummaryJson(truncate(event.summaryJson(), 1024));
        row.setCreateTime(now);
        row.setUpdateTime(now);
        try {
            webhookEventMapper.insert(row);
            return row;
        } catch (DuplicateKeyException ex) {
            BillingWebhookEventDO existing = webhookEventMapper.selectByProviderAndEventId(
                    provider.name(), event.providerEventId());
            if (existing == null) {
                throw ex;
            }
            return existing;
        }
    }

    private BillingOrderDO locateOrder(PaymentProviderType provider, String orderNo, String providerSessionId) {
        if (orderNo != null && !orderNo.isBlank()) {
            BillingOrderDO byOrderNo = orderMapper.selectByOrderNo(orderNo.trim());
            if (byOrderNo != null) {
                return byOrderNo;
            }
        }
        if (providerSessionId != null && !providerSessionId.isBlank()) {
            return orderMapper.selectByProviderAndSession(provider.name(), providerSessionId.trim());
        }
        return null;
    }

    private PaymentApplyResult applyPaidToOrder(BillingOrderDO order,
                                                PaymentProviderType provider,
                                                String incomingTradeNo,
                                                Long paidAmountMinor,
                                                String paidCurrency,
                                                LocalDateTime paidAt,
                                                LocalDateTime now,
                                                int depth) {
        BillingOrderStatus status = BillingOrderStatus.fromCode(order.getStatus());
        LocalDateTime effectivePaidAt = paidAt == null ? now : paidAt;

        if (status == BillingOrderStatus.FULFILLED) {
            if (sameTradeNo(order.getProviderTradeNo(), incomingTradeNo)) {
                return new PaymentApplyResult(PaymentApplyOutcome.ALREADY_FULFILLED, order, null, null);
            }
            return handleDuplicateTradeOnSettledOrder(
                    order, status, incomingTradeNo, paidAmountMinor, effectivePaidAt, now);
        }

        if (status == BillingOrderStatus.PAID) {
            if (sameTradeNo(order.getProviderTradeNo(), incomingTradeNo)) {
                return new PaymentApplyResult(PaymentApplyOutcome.READY_FOR_FULFILLMENT, order, null, null);
            }
            return transitionOrderToRefund(
                    order, status, REASON_DUPLICATE_TRADE, incomingTradeNo, paidAmountMinor, paidCurrency,
                    effectivePaidAt, false, now, depth);
        }

        if (status == BillingOrderStatus.REFUNDING) {
            if (sameTradeNo(order.getProviderTradeNo(), incomingTradeNo)) {
                BillingRefundDO existingRefund = findExistingRefund(order, incomingTradeNo);
                return new PaymentApplyResult(PaymentApplyOutcome.REFUND_ENQUEUED, order,
                        existingRefund == null ? null : existingRefund.getId(), order.getFailureCode());
            }
            return handleDuplicateTradeOnSettledOrder(
                    order, status, incomingTradeNo, paidAmountMinor, effectivePaidAt, now);
        }

        if (status == BillingOrderStatus.REFUNDED) {
            if (sameTradeNo(order.getProviderTradeNo(), incomingTradeNo)) {
                return new PaymentApplyResult(PaymentApplyOutcome.NOOP, order, null, null);
            }
            return handleDuplicateTradeOnSettledOrder(
                    order, status, incomingTradeNo, paidAmountMinor, effectivePaidAt, now);
        }

        if (status == BillingOrderStatus.REFUND_REQUIRED) {
            if (!sameTradeNo(order.getProviderTradeNo(), incomingTradeNo)) {
                return handleDuplicateTradeOnSettledOrder(
                        order, status, incomingTradeNo, paidAmountMinor, effectivePaidAt, now);
            }
            BillingRefundDO existingRefund = findExistingRefund(order, incomingTradeNo);
            return new PaymentApplyResult(PaymentApplyOutcome.REFUND_REQUIRED, order,
                    existingRefund == null ? null : existingRefund.getId(), order.getFailureCode());
        }

        if (status == BillingOrderStatus.CANCELED || status == BillingOrderStatus.EXPIRED
                || status == BillingOrderStatus.FAILED) {
            return transitionOrderToRefund(
                    order, status, "LATE_PAID_AFTER_CLOSED", incomingTradeNo, paidAmountMinor, paidCurrency,
                    effectivePaidAt, true, now, depth);
        }

        // 硬白名单守卫：严禁任何非 INIT/PENDING 状态跌落至 casMarkPaid 触发履约。
        if (status != BillingOrderStatus.INIT && status != BillingOrderStatus.PENDING) {
            throw new IllegalStateException("Unexpected order status for payment apply: " + order.getStatus());
        }

        boolean amountMatches = paidAmountMinor != null && paidAmountMinor.equals(order.getAmountMinor());
        boolean currencyMatches = paidCurrency != null && order.getCurrency().equalsIgnoreCase(paidCurrency.trim());
        if (!amountMatches || !currencyMatches) {
            return transitionOrderToRefund(
                    order, status, "AMOUNT_OR_CURRENCY_MISMATCH", incomingTradeNo, paidAmountMinor, paidCurrency,
                    effectivePaidAt, true, now, depth);
        }

        LocalDateTime nextRetryAt = now.plusSeconds(
                Math.max(5L, properties.getCompensation().getPaidRetryGraceSeconds()));
        int updated;
        try {
            updated = orderMapper.casMarkPaid(
                    order.getOrderNo(), status.name(), order.getVersion(),
                    incomingTradeNo, paidAmountMinor, effectivePaidAt, nextRetryAt);
        } catch (DuplicateKeyException ex) {
            // 命中 uk_sub_cycle_settled 或 uk_provider_trade_no 唯一冲突：禁止 500 死循环，安全转退款审计。
            log.error("billing_cas_mark_paid_duplicate_key orderNo={} provider={} tradeNo={} subNo={} cycleSeq={}",
                    order.getOrderNo(), provider.name(), incomingTradeNo, order.getSubscriptionNo(),
                    order.getCycleSeq(), ex);
            return transitionOrderToRefund(
                    order, status, "DUPLICATE_CYCLE_OR_TRADE", incomingTradeNo, paidAmountMinor, paidCurrency,
                    effectivePaidAt, true, now, depth);
        }
        BillingOrderDO latest = orderMapper.selectByOrderNo(order.getOrderNo());
        if (updated == 1 && latest != null) {
            log.info("billing_order_paid orderNo={} tenantId={} provider={} providerTradeNo={} paidAmountMinor={}",
                    latest.getOrderNo(), latest.getTenantId(), provider.name(), incomingTradeNo, paidAmountMinor);
            return new PaymentApplyResult(PaymentApplyOutcome.READY_FOR_FULFILLMENT, latest, null, null);
        }
        if (latest != null && depth < MAX_REFUND_CAS_RETRIES) {
            return applyPaidToOrder(
                    latest, provider, incomingTradeNo, paidAmountMinor, paidCurrency, paidAt, now, depth + 1);
        }
        throw new ServerException(BillingErrorCodeEnum.BILLING_SYNC_FAILED);
    }

    private PaymentApplyResult transitionOrderToRefund(BillingOrderDO order,
                                                       BillingOrderStatus currentStatus,
                                                       String failureCode,
                                                       String incomingTradeNo,
                                                       Long paidAmountMinor,
                                                       String paidCurrency,
                                                       LocalDateTime paidAt,
                                                       boolean autoRefundEligible,
                                                       LocalDateTime now,
                                                       int depth) {
        String effectiveTradeNo = incomingTradeNo != null ? incomingTradeNo : blankToNull(order.getProviderTradeNo());
        Long effectiveAmount = paidAmountMinor != null ? paidAmountMinor : order.getPaidAmountMinor();
        boolean hasValidMoney = effectiveTradeNo != null && effectiveAmount != null && effectiveAmount > 0L;
        boolean enableAutoRefund = autoRefundEligible && properties.getAutoRefund().isEnabled() && hasValidMoney;
        String targetStatus = enableAutoRefund
                ? BillingOrderStatus.REFUNDING.name()
                : BillingOrderStatus.REFUND_REQUIRED.name();
        String recordedCode = hasValidMoney ? failureCode : "MISSING_TRADE_OR_AMOUNT";

        int updated = orderMapper.casMarkRefundState(
                order.getOrderNo(), currentStatus.name(), order.getVersion(),
                targetStatus, recordedCode, incomingTradeNo, paidAmountMinor, paidAt);
        BillingOrderDO latest = orderMapper.selectByOrderNo(order.getOrderNo());
        if (updated != 1) {
            if (latest != null && depth < MAX_REFUND_CAS_RETRIES) {
                return applyPaidToOrder(
                        latest, PaymentProviderType.fromCode(order.getProvider()),
                        incomingTradeNo, paidAmountMinor, paidCurrency, paidAt, now, depth + 1);
            }
            throw new ServerException(BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }

        Long refundId = null;
        if (hasValidMoney) {
            BillingRefundDO refund = enqueueRefundIdempotently(
                    latest == null ? order : latest, effectiveTradeNo, effectiveAmount,
                    recordedCode, enableAutoRefund, now);
            refundId = refund == null ? null : refund.getId();
        }
        recordRefundRequiredMetric(order.getProvider(), recordedCode);
        log.error("billing_order_refund_required orderNo={} tenantId={} provider={} existingTradeNo={} "
                        + "incomingTradeNo={} failureCode={} targetStatus={} refundId={}",
                order.getOrderNo(), order.getTenantId(), order.getProvider(),
                order.getProviderTradeNo(), incomingTradeNo, recordedCode, targetStatus, refundId);
        PaymentApplyOutcome outcome = enableAutoRefund && refundId != null
                ? PaymentApplyOutcome.REFUND_ENQUEUED
                : PaymentApplyOutcome.REFUND_REQUIRED;
        return new PaymentApplyResult(outcome, latest == null ? order : latest, refundId, recordedCode);
    }

    private PaymentApplyResult handleDuplicateTradeOnSettledOrder(BillingOrderDO order,
                                                                  BillingOrderStatus currentStatus,
                                                                  String incomingTradeNo,
                                                                  Long paidAmountMinor,
                                                                  LocalDateTime paidAt,
                                                                  LocalDateTime now) {
        Long refundId = null;
        if (incomingTradeNo != null && paidAmountMinor != null && paidAmountMinor > 0L) {
            BillingRefundDO manualRefund = enqueueRefundIdempotently(
                    order, incomingTradeNo, paidAmountMinor, REASON_DUPLICATE_TRADE, false, now);
            refundId = manualRefund == null ? null : manualRefund.getId();
        }
        recordRefundRequiredMetric(order.getProvider(), REASON_DUPLICATE_TRADE);
        log.error("billing_order_duplicate_trade_manual_required orderNo={} tenantId={} provider={} "
                        + "status={} existingTradeNo={} incomingTradeNo={} paidAmountMinor={} paidAt={} refundId={}",
                order.getOrderNo(), order.getTenantId(), order.getProvider(), currentStatus.name(),
                order.getProviderTradeNo(), incomingTradeNo, paidAmountMinor, paidAt, refundId);
        return new PaymentApplyResult(PaymentApplyOutcome.REFUND_REQUIRED, order, refundId, REASON_DUPLICATE_TRADE);
    }

    private BillingRefundDO enqueueRefundIdempotently(BillingOrderDO order,
                                                      String targetTradeNo,
                                                      Long refundAmountMinor,
                                                      String reasonCode,
                                                      boolean autoRefundEnabled,
                                                      LocalDateTime now) {
        BillingRefundDO existing = refundMapper.selectByProviderAndTradeNo(order.getProvider(), targetTradeNo);
        if (existing != null) {
            return existing;
        }
        BillingRefundDO row = new BillingRefundDO();
        row.setRefundNo(BillingRefundNoGenerator.nextRefundNo(clock));
        row.setOrderNo(order.getOrderNo());
        row.setTenantId(order.getTenantId());
        row.setProvider(order.getProvider());
        row.setTargetProviderTradeNo(targetTradeNo);
        row.setCurrency(order.getCurrency());
        row.setRefundAmountMinor(refundAmountMinor);
        row.setReasonCode(truncate(reasonCode, 64));
        if (autoRefundEnabled) {
            row.setStatus(BillingRefundStatus.PENDING.name());
            row.setNextRetryAt(now.plusSeconds(
                    Math.max(5L, properties.getAutoRefund().getFirstRetryDelaySeconds())));
        } else {
            row.setStatus(BillingRefundStatus.MANUAL_REQUIRED.name());
            row.setFailureCode(truncate(reasonCode, 64));
            row.setFailureMessage("自动退款未开启或该异常原因仅允许人工审核退款");
            row.setNextRetryAt(null);
        }
        row.setRetryCount(0);
        row.setVersion(0L);
        row.setCreateTime(now);
        row.setUpdateTime(now);
        try {
            refundMapper.insert(row);
            return row;
        } catch (DuplicateKeyException ex) {
            BillingRefundDO concurrent = refundMapper.selectByProviderAndTradeNo(order.getProvider(), targetTradeNo);
            if (concurrent != null) {
                return concurrent;
            }
            throw ex;
        }
    }

    private BillingRefundDO findExistingRefund(BillingOrderDO order, String incomingTradeNo) {
        String tradeNo = incomingTradeNo != null ? incomingTradeNo : blankToNull(order.getProviderTradeNo());
        if (tradeNo != null) {
            BillingRefundDO byTrade = refundMapper.selectByProviderAndTradeNo(order.getProvider(), tradeNo);
            if (byTrade != null) {
                return byTrade;
            }
        }
        return refundMapper.selectLatestByOrderNo(order.getOrderNo());
    }

    private void recordRefundRequiredMetric(String provider, String reason) {
        meterRegistry.counter("verse.billing.order.refund_required.total",
                "provider", provider == null ? "UNKNOWN" : provider,
                "reason", reason == null ? "UNKNOWN" : reason).increment();
    }

    private static boolean isSubscriptionProtocolAction(GatewayWebhookAction action) {
        return action == GatewayWebhookAction.SUBSCRIPTION_SIGNED
                || action == GatewayWebhookAction.SUBSCRIPTION_RENEWAL_PAID
                || action == GatewayWebhookAction.SUBSCRIPTION_RENEWAL_FAILED
                || action == GatewayWebhookAction.SUBSCRIPTION_UPDATED
                || action == GatewayWebhookAction.SUBSCRIPTION_DELETED;
    }

    private static boolean sameTradeNo(String existingTradeNo, String incomingTradeNo) {
        if (existingTradeNo == null || incomingTradeNo == null) {
            return true;
        }
        return existingTradeNo.equals(incomingTradeNo);
    }

    private static boolean isWebhookSettledStatus(String rawStatus) {
        BillingOrderStatus parsed = BillingOrderStatus.fromCode(rawStatus);
        return parsed != null && parsed.isWebhookSettled();
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    /** 创单预占结果（自动续费单附带新建的 PENDING_SIGN 订阅及可复用的渠道客户 ID）。 */
    public record CreateInitResult(BillingOrderDO order,
                                   boolean newlyCreated,
                                   BillingSubscriptionDO subscription,
                                   String reusableCustomerId) {

        /** 兼容单次支付 2 参构造。 */
        public CreateInitResult(BillingOrderDO order, boolean newlyCreated) {
            this(order, newlyCreated, null, null);
        }
    }

    /** 支付入账结果枚举。 */
    public enum PaymentApplyOutcome {
        /** 已落库 PAID，准备执行 TX2 履约。 */
        READY_FOR_FULFILLMENT,
        /** 订单此前已履约且流水号一致。 */
        ALREADY_FULFILLED,
        /** 已落库自动退款任务，准备在事务外执行原路退款。 */
        REFUND_ENQUEUED,
        /** 出现异常冲突，需人工介入退款。 */
        REFUND_REQUIRED,
        /** 无状态变化。 */
        NOOP
    }

    /** 查单/入账应用结果。 */
    public record PaymentApplyResult(PaymentApplyOutcome outcome,
                                     BillingOrderDO order,
                                     Long refundId,
                                     String reason,
                                     String unbindSubscriptionNo) {

        /** 兼容 4 参构造。 */
        public PaymentApplyResult(PaymentApplyOutcome outcome, BillingOrderDO order, Long refundId, String reason) {
            this(outcome, order, refundId, reason, null);
        }
    }

    /** 关单 CAS 事务结果（携带本次是否实际完成状态跃迁）。 */
    public record MarkClosedResult(BillingOrderDO order, boolean transitioned) {
    }

    /** TX3 永久履约冲突结果。 */
    public record FulfillConflictTxResult(BillingOrderDO order, Long refundId) {
    }

    /** Webhook 事务结果枚举。 */
    public enum WebhookTxOutcome {
        /** 已处理完成的重复回调，直接确认。 */
        DUPLICATE_DONE,
        /** 合法但无需业务推进的忽略事件。 */
        IGNORED,
        /** 需在事务外执行 Capture（预留扩展）。 */
        NEEDS_CAPTURE,
        /** 已入账 PAID，继续执行 TX2 履约。 */
        READY_FOR_FULFILLMENT,
        /** 已在 TX1 内完结（如关闭单或已履约同号重复）。 */
        COMPLETED_NO_FULFILL,
        /** 异常冲突已标记退款（若带 refundId 且开启自动退则在事务外非阻塞执行），返回成功应答止损重试。 */
        REFUND_REQUIRED,
        /** 订阅协议专用回调（签约、周期扣款成功/失败、订阅变更/解约），交由订阅编排服务处理。 */
        SUBSCRIPTION_EVENT
    }

    /** Webhook 事务结果。 */
    public record WebhookTxResult(WebhookTxOutcome outcome,
                                  Long eventId,
                                  BillingOrderDO order,
                                  Long refundId,
                                  String reason,
                                  String unbindSubscriptionNo,
                                  boolean closedTransitioned) {

        /** 兼容 5 参构造。 */
        public WebhookTxResult(WebhookTxOutcome outcome, Long eventId, BillingOrderDO order,
                               Long refundId, String reason) {
            this(outcome, eventId, order, refundId, reason, null, false);
        }

        /** 兼容 6 参构造。 */
        public WebhookTxResult(WebhookTxOutcome outcome, Long eventId, BillingOrderDO order,
                               Long refundId, String reason, String unbindSubscriptionNo) {
            this(outcome, eventId, order, refundId, reason, unbindSubscriptionNo, false);
        }

        static WebhookTxResult duplicateDone(Long eventId, BillingOrderDO order) {
            return new WebhookTxResult(WebhookTxOutcome.DUPLICATE_DONE, eventId, order, null, null, null, false);
        }

        static WebhookTxResult ignored(Long eventId, BillingOrderDO order) {
            return new WebhookTxResult(WebhookTxOutcome.IGNORED, eventId, order, null, null, null, false);
        }

        static WebhookTxResult needsCapture(Long eventId, BillingOrderDO order) {
            return new WebhookTxResult(WebhookTxOutcome.NEEDS_CAPTURE, eventId, order, null, null, null, false);
        }

        static WebhookTxResult readyForFulfillment(Long eventId, BillingOrderDO order) {
            return new WebhookTxResult(WebhookTxOutcome.READY_FOR_FULFILLMENT, eventId, order, null, null, null, false);
        }

        static WebhookTxResult completedNoFulfill(Long eventId, BillingOrderDO order) {
            return completedNoFulfill(eventId, order, null, false);
        }

        static WebhookTxResult completedNoFulfill(Long eventId, BillingOrderDO order, String unbindSubNo) {
            return completedNoFulfill(eventId, order, unbindSubNo, false);
        }

        static WebhookTxResult completedNoFulfill(Long eventId, BillingOrderDO order,
                                                  String unbindSubNo, boolean closedTransitioned) {
            return new WebhookTxResult(
                    WebhookTxOutcome.COMPLETED_NO_FULFILL, eventId, order, null, null, unbindSubNo, closedTransitioned);
        }

        static WebhookTxResult refundAction(Long eventId, BillingOrderDO order, Long refundId, String reason) {
            return refundAction(eventId, order, refundId, reason, null);
        }

        static WebhookTxResult refundAction(Long eventId, BillingOrderDO order, Long refundId,
                                            String reason, String unbindSubNo) {
            return new WebhookTxResult(
                    WebhookTxOutcome.REFUND_REQUIRED, eventId, order, refundId, reason, unbindSubNo, false);
        }

        static WebhookTxResult subscriptionEvent(Long eventId) {
            return new WebhookTxResult(WebhookTxOutcome.SUBSCRIPTION_EVENT, eventId, null, null, null, null, false);
        }
    }
}
