package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingRefundStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundQueryCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundState;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanRefundBarrierCommand;
import com.yonagi.verse.modules.tenant.api.TenantPlanRefundBarrierResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;

/**
 * 支付异常/迟到付款自动原路退款编排器（事务外执行）。
 *
 * <p>严格维护四大资金安全红线：1）全局开关 {@code verse.billing.auto-refund.enabled} 可秒级熔断；
 * 2）任何退款外呼前必须先经 {@link TenantPlanFulfillmentPort#reserveRefundBarrier} 写入数据库级
 * {@code ABORTED_FOR_REFUND} 互斥墓碑，绝不对已履约订单发起退款；3）非首次调用强制先查 {@code queryRefund} 再退；
 * 4）所有瞬时异常在本类内部消化并转指数退避，绝不向上抛出破坏 Webhook HTTP 200 应答。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingRefundCoordinator {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final BillingProperties properties;
    private final BillingRefundMapper refundMapper;
    private final BillingOrderMapper orderMapper;
    private final BillingRefundTxService refundTxService;
    private final BillingGatewayRegistry gatewayRegistry;
    private final TenantPlanFulfillmentPort tenantFulfillmentPort;
    private final RedissonClient redissonClient;
    private final Clock clock = Clock.system(SHANGHAI);

    /**
     * 若开启自动退款则非阻塞尝试执行一次退款（供 Webhook、{@code /sync}、履约冲突及补偿作业统一调用）。
     *
     * <p>本方法内部吞掉可重试 {@link RuntimeException} 并推进退避，确保上层 Webhook 始终可安全返回 200。</p>
     */
    public void executeRefundIfEnabled(Long refundId) {
        if (refundId == null || !properties.getAutoRefund().isEnabled()) {
            return;
        }
        try {
            runWithRefundLock(refundId, () -> executeLocked(refundId));
        } catch (RuntimeException ex) {
            log.warn("billing_refund_coordinator_unexpected_error refundId={} type={}",
                    refundId, ex.getClass().getSimpleName(), ex);
        }
    }

    /**
     * 供管理员手动 {@code /sync} 触发退款状态核查或推进：
     * 若退款单处于未到期的 60s 安全租约内，仅执行只读 {@code queryRefund} 探测，绝不递增 {@code retry_count} 或重发退款。
     */
    public void syncOrExecuteRefund(Long refundId) {
        if (refundId == null || !properties.getAutoRefund().isEnabled()) {
            return;
        }
        try {
            BillingRefundDO current = refundMapper.selectByRefundId(refundId);
            if (current == null) {
                return;
            }
            BillingRefundStatus status = BillingRefundStatus.fromCode(current.getStatus());
            if (status == null || status.isTerminal()) {
                return;
            }
            LocalDateTime now = LocalDateTime.now(clock);
            if (status == BillingRefundStatus.PROCESSING
                    && current.getNextRetryAt() != null && current.getNextRetryAt().isAfter(now)) {
                readOnlyProbeProcessingRefund(current);
                return;
            }
            runWithRefundLock(refundId, () -> executeLocked(refundId));
        } catch (RuntimeException ex) {
            log.warn("billing_refund_sync_error refundId={} type={}", refundId, ex.getClass().getSimpleName());
        }
    }

    private void executeLocked(Long refundId) {
        BillingRefundTxService.ClaimResult claim = refundTxService.claimForExecutionTx(refundId);
        if (claim.outcome() != BillingRefundTxService.ClaimOutcome.CLAIMED || claim.refund() == null) {
            return;
        }
        BillingRefundDO refund = claim.refund();
        BillingOrderDO order = orderMapper.selectByOrderNo(refund.getOrderNo());
        if (order == null || BillingOrderStatus.FULFILLED.name().equals(order.getStatus())) {
            refundTxService.markManualRequiredTx(
                    refund.getId(), refund.getVersion(),
                    "ORDER_ALREADY_FULFILLED",
                    "订单已处于 FULFILLED 或不存在，阻断自动退款",
                    "blocked_already_fulfilled");
            return;
        }

        // 数据库级严格互斥屏障：与 fulfillPaidOrder 共用 SELECT t_tenant FOR UPDATE + uk_order_no。
        TenantPlanRefundBarrierResult barrier;
        try {
            barrier = tenantFulfillmentPort.reserveRefundBarrier(new TenantPlanRefundBarrierCommand(
                    order.getOrderNo(),
                    order.getTenantId(),
                    order.getOperatorId(),
                    order.getOrderType(),
                    order.getFromPlanTier(),
                    TenantPlanTier.fromCode(order.getTargetPlanTier()),
                    order.getBillingCycle(),
                    refund.getReasonCode()));
        } catch (RuntimeException ex) {
            refundTxService.scheduleRetryOrExhaustTx(
                    refund.getId(), refund.getVersion(), null,
                    "BARRIER_TRANSIENT_ERROR", ex.getClass().getSimpleName());
            return;
        }

        if (barrier == TenantPlanRefundBarrierResult.ALREADY_FULFILLED) {
            refundTxService.markManualRequiredTx(
                    refund.getId(), refund.getVersion(),
                    "ORDER_ALREADY_FULFILLED",
                    "租户履约账本已存在 FULFILLED 记录，硬阻断自动退款",
                    "blocked_already_fulfilled");
            return;
        }

        PaymentProviderType providerType = PaymentProviderType.fromCode(refund.getProvider());
        PaymentGateway gateway = gatewayRegistry.findSettlementGateway(providerType);
        if (gateway == null) {
            refundTxService.scheduleRetryOrExhaustTx(
                    refund.getId(), refund.getVersion(), null,
                    "PROVIDER_NOT_CONFIGURED", "支付渠道结算凭据未配置");
            return;
        }

        GatewayRefundResult result;
        try {
            result = invokeGatewayRefund(gateway, order, refund, claim.strictFirstSend());
        } catch (RuntimeException ex) {
            refundTxService.scheduleRetryOrExhaustTx(
                    refund.getId(), refund.getVersion(), null,
                    "GATEWAY_RETRYABLE_ERROR", ex.getClass().getSimpleName());
            return;
        }

        applyGatewayResult(refund, result);
    }

    private GatewayRefundResult invokeGatewayRefund(PaymentGateway gateway,
                                                    BillingOrderDO order,
                                                    BillingRefundDO refund,
                                                    boolean strictFirstSend) {
        if (!strictFirstSend) {
            // 非首次（超时重试、崩溃恢复、运维重驱）强制先查渠道退款状态，防重复发起。
            GatewayRefundResult queried = gateway.queryRefund(new GatewayRefundQueryCommand(
                    refund.getOrderNo(),
                    refund.getTargetProviderTradeNo(),
                    refund.getRefundNo(),
                    refund.getProviderRefundNo(),
                    refund.getRefundAmountMinor()));
            if (queried.state() != GatewayRefundState.NOT_FOUND) {
                return queried;
            }
        }
        return gateway.refundOrder(new GatewayRefundCommand(
                refund.getOrderNo(),
                order.getProviderSessionId(),
                refund.getTargetProviderTradeNo(),
                refund.getRefundNo(),
                BillingCurrency.fromCode(refund.getCurrency()),
                refund.getRefundAmountMinor(),
                refund.getReasonCode()));
    }

    private void readOnlyProbeProcessingRefund(BillingRefundDO refund) {
        PaymentProviderType providerType = PaymentProviderType.fromCode(refund.getProvider());
        PaymentGateway gateway = gatewayRegistry.findSettlementGateway(providerType);
        if (gateway == null) {
            return;
        }
        GatewayRefundResult queried = gateway.queryRefund(new GatewayRefundQueryCommand(
                refund.getOrderNo(),
                refund.getTargetProviderTradeNo(),
                refund.getRefundNo(),
                refund.getProviderRefundNo(),
                refund.getRefundAmountMinor()));
        if (queried.state() == GatewayRefundState.SUCCEEDED) {
            refundTxService.markSucceededTx(
                    refund.getId(), refund.getVersion(), queried.providerRefundNo(), queried.refundedAt());
        } else if (queried.state() == GatewayRefundState.FAILED_TERMINAL) {
            refundTxService.markManualRequiredTx(
                    refund.getId(), refund.getVersion(),
                    queried.failureCode(), queried.failureMessage(), "manual_required");
        }
        // 仍处于 PROCESSING 或 NOT_FOUND 时不递增 retry_count，等待当前 60s 租约结束后由补偿作业接管。
    }

    private void applyGatewayResult(BillingRefundDO refund, GatewayRefundResult result) {
        if (result == null) {
            refundTxService.scheduleRetryOrExhaustTx(
                    refund.getId(), refund.getVersion(), null, "EMPTY_GATEWAY_RESULT", "渠道返回空退款结果");
            return;
        }
        switch (result.state()) {
            case SUCCEEDED -> refundTxService.markSucceededTx(
                    refund.getId(), refund.getVersion(), result.providerRefundNo(), result.refundedAt());
            case PROCESSING, NOT_FOUND -> refundTxService.scheduleRetryOrExhaustTx(
                    refund.getId(), refund.getVersion(), result.providerRefundNo(),
                    result.failureCode(), result.failureMessage());
            case FAILED_TERMINAL -> refundTxService.markManualRequiredTx(
                    refund.getId(), refund.getVersion(),
                    result.failureCode(), result.failureMessage(), "manual_required");
            default -> refundTxService.scheduleRetryOrExhaustTx(
                    refund.getId(), refund.getVersion(), result.providerRefundNo(),
                    "UNKNOWN_REFUND_STATE", "未知渠道退款状态");
        }
    }

    private void runWithRefundLock(Long refundId, Runnable action) {
        RLock lock;
        try {
            lock = redissonClient.getLock(RedisKeyConstant.BILLING_REFUND_LOCK_KEY + refundId);
        } catch (RuntimeException ex) {
            // Redis 故障平滑降级，强互斥由 DB TX-R1 乐观锁与 60s 租约兜底。
            log.warn("billing_refund_lock_redis_degraded refundId={} type={}",
                    refundId, ex.getClass().getSimpleName());
            action.run();
            return;
        }
        boolean locked = false;
        try {
            boolean degraded = false;
            try {
                locked = lock.tryLock(0L, TimeUnit.SECONDS);
            } catch (RuntimeException ex) {
                // Redis 故障平滑降级，强互斥由 DB TX-R1 乐观锁与 60s 租约兜底。
                log.warn("billing_refund_lock_redis_degraded refundId={} type={}",
                        refundId, ex.getClass().getSimpleName());
                degraded = true;
            }
            if (!locked && !degraded) {
                return;
            }
            action.run();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked) {
                try {
                    // unlock 原子校验持锁线程，避免前置远程 isHeldByCurrentThread 异常逃逸 finally。
                    lock.unlock();
                } catch (RuntimeException ex) {
                    log.warn("billing_refund_lock_unlock_failed refundId={}", refundId, ex);
                }
            }
        }
    }
}
