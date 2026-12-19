package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingCycle;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingOrderNoGenerator;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingRefundNoGenerator;
import com.yonagi.verse.modules.billing.domain.BillingRefundStatus;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingWebhookEventDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingWebhookEventMapper;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
@RequiredArgsConstructor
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
    private final Clock clock = Clock.system(SHANGHAI);

    /**
     * TX-A：校验团队管理员权限、先判客户端幂等、再校版本与资格、落库 INIT 并依赖 {@code uk_active_tenant} 强互斥。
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
                                              String clientRequestId) {
        TenantAccessPort.TenantSnapshot tenant = tenantAccess.requireContext(actor, tenantId);
        tenantAccess.requireAdmin(actor.getUserId(), tenantId);
        if (TENANT_TYPE_PERSONAL.equals(tenant.type())) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_PERSONAL_UPGRADE_FORBIDDEN);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        // 1. 先按 uk_tenant_client_req 判客户端幂等（防止已终态重放误报版本冲突）。
        BillingOrderDO existing = orderMapper.selectByTenantAndClientRequestId(tenantId, clientRequestId);
        if (existing != null) {
            return handleExistingIdempotentOrder(
                    existing, orderType, targetPlan, billingCycle, provider, expectedPlanVersion, now);
        }

        // 2. 校验租户实时方案版本与升级/续费资格。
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

        long amountMinor = BillingPricingPolicy.resolveAmountMinor(targetPlan, billingCycle, currency);
        LocalDateTime expiresAt = now.plusMinutes(Math.max(1, properties.getOrderExpireMinutes()));
        LocalDateTime initNextRetryAt = now.plusSeconds(
                Math.max(30L, properties.getCompensation().getInitUnknownGraceSeconds()));

        for (int attempt = 0; attempt < MAX_ORDER_NO_RETRIES; attempt++) {
            BillingOrderDO order = new BillingOrderDO();
            order.setOrderNo(BillingOrderNoGenerator.nextOrderNo(clock));
            order.setTenantId(tenantId);
            order.setOperatorId(actor.getUserId());
            order.setClientRequestId(clientRequestId);
            order.setOrderType(orderType.name());
            order.setFromPlanTier(currentPlan.name());
            order.setTargetPlanTier(targetPlan.name());
            order.setBillingCycle(billingCycle.name());
            order.setExpectedPlanVersion(expectedPlanVersion);
            order.setProvider(provider.name());
            order.setCurrency(currency.name());
            order.setAmountMinor(amountMinor);
            order.setStatus(BillingOrderStatus.INIT.name());
            order.setExpiresAt(expiresAt);
            order.setRetryCount(0);
            order.setNextRetryAt(initNextRetryAt);
            order.setVersion(0L);
            order.setCreateTime(now);
            order.setUpdateTime(now);
            try {
                orderMapper.insert(order);
                return new CreateInitResult(order, true);
            } catch (DuplicateKeyException ex) {
                BillingOrderDO sameClient = orderMapper.selectByTenantAndClientRequestId(tenantId, clientRequestId);
                if (sameClient != null) {
                    return handleExistingIdempotentOrder(
                            sameClient, orderType, targetPlan, billingCycle, provider, expectedPlanVersion, now);
                }
                BillingOrderDO active = orderMapper.selectActiveByTenant(tenantId);
                if (active != null) {
                    throw new ClientException(BillingErrorCodeEnum.BILLING_PENDING_ORDER_EXISTS);
                }
                // 极小概率 order_no 碰撞，重试生成单号。
                if (attempt == MAX_ORDER_NO_RETRIES - 1) {
                    throw new ServerException("创建支付订单号冲突，请稍后重试", ex,
                            BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
                }
            }
        }
        throw new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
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

    /**
     * TX1（Webhook 路径）：同事务落库回调事件并核验金额/币种/流水号推进订单入账；
     * 若遇 {@code uk_provider_event} 重复投递，仅在事件已终态且订单已终态时短路，保证 TX2 失败后可继续重试。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public WebhookTxResult recordWebhookAndApplyTx(PaymentProviderType provider,
                                                   GatewayWebhookEvent event,
                                                   String payloadDigest) {
        LocalDateTime now = LocalDateTime.now(clock);
        String incomingTradeNo = blankToNull(event.providerTradeNo());

        BillingWebhookEventDO eventRow = upsertOrLoadWebhookEvent(provider, event, payloadDigest, incomingTradeNo, now);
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
            if (status == BillingOrderStatus.PENDING || status == BillingOrderStatus.INIT) {
                orderMapper.casMarkClosed(
                        order.getOrderNo(), status.name(), order.getVersion(),
                        BillingOrderStatus.FAILED.name(), truncate(event.eventType(), 64), now, null);
                order = orderMapper.selectByOrderNo(order.getOrderNo());
            }
            webhookEventMapper.updateProcessStatus(eventRow.getId(), EVENT_PROCESSED, order.getOrderNo(), null, now);
            return WebhookTxResult.completedNoFulfill(eventRow.getId(), order);
        }

        // event.action() == PAID
        PaymentApplyResult applied = applyPaidToOrder(
                order, provider, incomingTradeNo, event.paidAmountMinor(), event.currency(), event.paidAt(), now, 0);
        if (applied.outcome() == PaymentApplyOutcome.READY_FOR_FULFILLMENT) {
            return WebhookTxResult.readyForFulfillment(eventRow.getId(), applied.order());
        }
        webhookEventMapper.updateProcessStatus(
                eventRow.getId(), EVENT_PROCESSED, applied.order().getOrderNo(), applied.reason(), now);
        if (applied.outcome() == PaymentApplyOutcome.REFUND_ENQUEUED
                || applied.outcome() == PaymentApplyOutcome.REFUND_REQUIRED) {
            return WebhookTxResult.refundAction(
                    eventRow.getId(), applied.order(), applied.refundId(), applied.reason());
        }
        return WebhookTxResult.completedNoFulfill(eventRow.getId(), applied.order());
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
        LocalDateTime now = LocalDateTime.now(clock);
        return applyPaidToOrder(
                order, provider, blankToNull(queryResult.providerTradeNo()),
                queryResult.paidAmountMinor(), queryResult.currency(), queryResult.paidAt(), now, 0);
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
        LocalDateTime now = LocalDateTime.now(clock);
        orderMapper.casMarkClosed(
                orderNo, expectedStatus.name(), expectedVersion,
                targetStatus.name(), truncate(failureCode, 64), now, postCloseProbeAt);
        return orderMapper.selectByOrderNo(orderNo);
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

    private CreateInitResult handleExistingIdempotentOrder(BillingOrderDO existing,
                                                           BillingOrderType orderType,
                                                           TenantPlanTier targetPlan,
                                                           BillingCycle billingCycle,
                                                           PaymentProviderType provider,
                                                           Long expectedPlanVersion,
                                                           LocalDateTime now) {
        boolean sameRequest = Objects.equals(existing.getOrderType(), orderType.name())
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
                    order, status, REASON_DUPLICATE_TRADE, incomingTradeNo, paidAmountMinor, effectivePaidAt,
                    false, now, depth);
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
                    order, status, "LATE_PAID_AFTER_CLOSED", incomingTradeNo, paidAmountMinor, effectivePaidAt,
                    true, now, depth);
        }

        // 硬白名单守卫：严禁任何非 INIT/PENDING 状态跌落至 casMarkPaid 触发履约。
        if (status != BillingOrderStatus.INIT && status != BillingOrderStatus.PENDING) {
            throw new IllegalStateException("Unexpected order status for payment apply: " + order.getStatus());
        }

        boolean amountMatches = paidAmountMinor != null && paidAmountMinor.equals(order.getAmountMinor());
        boolean currencyMatches = paidCurrency != null && order.getCurrency().equalsIgnoreCase(paidCurrency.trim());
        if (!amountMatches || !currencyMatches) {
            return transitionOrderToRefund(
                    order, status, "AMOUNT_OR_CURRENCY_MISMATCH", incomingTradeNo, paidAmountMinor, effectivePaidAt,
                    true, now, depth);
        }

        LocalDateTime nextRetryAt = now.plusSeconds(
                Math.max(5L, properties.getCompensation().getPaidRetryGraceSeconds()));
        int updated = orderMapper.casMarkPaid(
                order.getOrderNo(), status.name(), order.getVersion(),
                incomingTradeNo, paidAmountMinor, effectivePaidAt, nextRetryAt);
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
            // 并发版本号冲突（如关闭后延迟巡检刚推进 next_retry_at），重读最新订单有限次重入，绝不漏退或插脏退款单。
            if (latest != null && depth < MAX_REFUND_CAS_RETRIES) {
                return applyPaidToOrder(
                        latest, PaymentProviderType.fromCode(order.getProvider()),
                        incomingTradeNo, paidAmountMinor, order.getCurrency(), paidAt, now, depth + 1);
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

    /**
     * 已履约或已退款订单收到异流水号双付：绝不覆盖原单状态与原首付流水号，按新流水号落 MANUAL_REQUIRED 人工审计单。
     */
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
        if (currentStatus == BillingOrderStatus.FULFILLED) {
            // 仅告警并记录人工退款单，保持已履约原单 status 与 provider_trade_no 完整不可篡改。
            recordRefundRequiredMetric(order.getProvider(), REASON_DUPLICATE_TRADE);
        } else {
            recordRefundRequiredMetric(order.getProvider(), REASON_DUPLICATE_TRADE);
        }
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

    /** 创单预占结果。 */
    public record CreateInitResult(BillingOrderDO order, boolean newlyCreated) {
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
                                     String reason) {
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
        REFUND_REQUIRED
    }

    /** Webhook 事务结果。 */
    public record WebhookTxResult(WebhookTxOutcome outcome,
                                  Long eventId,
                                  BillingOrderDO order,
                                  Long refundId,
                                  String reason) {

        static WebhookTxResult duplicateDone(Long eventId, BillingOrderDO order) {
            return new WebhookTxResult(WebhookTxOutcome.DUPLICATE_DONE, eventId, order, null, null);
        }

        static WebhookTxResult ignored(Long eventId, BillingOrderDO order) {
            return new WebhookTxResult(WebhookTxOutcome.IGNORED, eventId, order, null, null);
        }

        static WebhookTxResult needsCapture(Long eventId, BillingOrderDO order) {
            return new WebhookTxResult(WebhookTxOutcome.NEEDS_CAPTURE, eventId, order, null, null);
        }

        static WebhookTxResult readyForFulfillment(Long eventId, BillingOrderDO order) {
            return new WebhookTxResult(WebhookTxOutcome.READY_FOR_FULFILLMENT, eventId, order, null, null);
        }

        static WebhookTxResult completedNoFulfill(Long eventId, BillingOrderDO order) {
            return new WebhookTxResult(WebhookTxOutcome.COMPLETED_NO_FULFILL, eventId, order, null, null);
        }

        static WebhookTxResult refundAction(Long eventId, BillingOrderDO order, Long refundId, String reason) {
            return new WebhookTxResult(WebhookTxOutcome.REFUND_REQUIRED, eventId, order, refundId, reason);
        }
    }
}
