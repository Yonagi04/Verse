package com.yonagi.verse.modules.billing.job;

import com.yonagi.verse.common.config.SchedulingConfig;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingRefundStatus;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.service.BillingOrderTxService;
import com.yonagi.verse.modules.billing.service.BillingRefundCoordinator;
import com.yonagi.verse.modules.billing.service.BillingSyncService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 支付订单滞留补偿、自动原路退款重试、超时关单与关闭后迟到付款巡检定时作业。
 *
 * <p>严格按资金优先级在单轮 12s 墙钟预算内调度：
 * 1）{@code PAID} 履约 → 2）{@code t_billing_refund}（{@code PENDING}/{@code PROCESSING}）自动退款 →
 * 3）{@code INIT} 未知创单 → 4）{@code PENDING} 超时关单 → 5）{@code CANCELED}/{@code EXPIRED} 关闭后延迟巡检（限批最多 5 笔）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BillingOrderCompensationJob {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int ALERT_RETRY_THRESHOLD = 5;
    private static final int MAX_POST_CLOSE_PROBE_BATCH = 5;

    private final BillingProperties properties;
    private final BillingOrderMapper orderMapper;
    private final BillingRefundMapper refundMapper;
    private final BillingSyncService syncService;
    private final BillingRefundCoordinator refundCoordinator;
    private final BillingOrderTxService txService;
    private final RedissonClient redissonClient;
    private final MeterRegistry meterRegistry;
    private final Clock clock = Clock.system(SHANGHAI);

    /** 每 30 秒执行一次有界补偿扫描（按资金优先级依次调度）。 */
    @Scheduled(fixedDelayString = "${verse.billing.compensation.fixed-delay-ms:30000}",
            scheduler = SchedulingConfig.MAINTENANCE_SCHEDULER)
    public void runCompensationCycle() {
        if (!properties.getCompensation().isEnabled()) {
            return;
        }
        RLock lock = redissonClient.getLock(RedisKeyConstant.BILLING_COMPENSATION_LOCK_KEY);
        boolean locked = false;
        try {
            try {
                locked = lock.tryLock(0L, TimeUnit.SECONDS);
            } catch (RuntimeException ex) {
                log.warn("billing_compensation_lock_unavailable type={}", ex.getClass().getSimpleName());
                return;
            }
            if (!locked) {
                return;
            }
            long deadlineNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(Math.max(1000L, properties.getCompensation().getRunBudgetMs()));
            int batchSize = Math.max(1, properties.getCompensation().getBatchSize());

            // 严格资金优先级顺序，防止大量未付过期单饿死真实资金履约与自动退款。
            processOrderPhase(BillingOrderStatus.PAID, batchSize, deadlineNanos);
            if (properties.getAutoRefund().isEnabled()) {
                processRefundPhase(BillingRefundStatus.PENDING, batchSize, deadlineNanos);
                processRefundPhase(BillingRefundStatus.PROCESSING, batchSize, deadlineNanos);
            }
            processOrderPhase(BillingOrderStatus.INIT, batchSize, deadlineNanos);
            processOrderPhase(BillingOrderStatus.PENDING, batchSize, deadlineNanos);
            if (properties.getPostCloseProbe().isEnabled()) {
                int probeBatch = Math.min(batchSize, MAX_POST_CLOSE_PROBE_BATCH);
                processPostCloseProbePhase(BillingOrderStatus.CANCELED, probeBatch, deadlineNanos);
                processPostCloseProbePhase(BillingOrderStatus.EXPIRED, probeBatch, deadlineNanos);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked) {
                try {
                    // unlock 原子校验持锁线程，避免前置远程 isHeldByCurrentThread 异常逃逸 finally。
                    lock.unlock();
                } catch (RuntimeException ex) {
                    log.warn("billing_compensation_unlock_failed", ex);
                }
            }
        }
    }

    private void processOrderPhase(BillingOrderStatus status, int batchSize, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        List<BillingOrderDO> dueOrders = orderMapper.selectDueForCompensation(status.name(), now, batchSize);
        for (BillingOrderDO order : dueOrders) {
            if (System.nanoTime() >= deadlineNanos) {
                recordRunMetric(status.name(), "budget_exceeded");
                return;
            }
            try {
                syncService.compensateOrder(order);
                recordRunMetric(status.name(), "ok");
            } catch (RuntimeException ex) {
                int currentRetry = order.getRetryCount() == null ? 0 : order.getRetryCount();
                txService.scheduleNextRetryTx(order.getOrderNo(), status, order.getVersion(), currentRetry);
                recordRunMetric(status.name(), "retry_scheduled");
                if (currentRetry + 1 >= ALERT_RETRY_THRESHOLD) {
                    log.error("billing_compensation_retry_exceeded orderNo={} status={} retryCount={} type={}",
                            order.getOrderNo(), status.name(), currentRetry + 1, ex.getClass().getSimpleName(), ex);
                } else {
                    log.warn("billing_compensation_item_failed orderNo={} status={} retryCount={} type={}",
                            order.getOrderNo(), status.name(), currentRetry + 1, ex.getClass().getSimpleName());
                }
            }
        }
    }

    private void processRefundPhase(BillingRefundStatus status, int batchSize, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        List<BillingRefundDO> dueRefunds = refundMapper.selectDueForRetry(status.name(), now, batchSize);
        for (BillingRefundDO refund : dueRefunds) {
            if (System.nanoTime() >= deadlineNanos) {
                recordRunMetric("REFUND_" + status.name(), "budget_exceeded");
                return;
            }
            refundCoordinator.executeRefundIfEnabled(refund.getId());
            recordRunMetric("REFUND_" + status.name(), "ok");
        }
    }

    private void processPostCloseProbePhase(BillingOrderStatus status, int batchSize, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        List<BillingOrderDO> dueOrders = orderMapper.selectDueForCompensation(status.name(), now, batchSize);
        for (BillingOrderDO order : dueOrders) {
            if (System.nanoTime() >= deadlineNanos) {
                recordRunMetric("PROBE_" + status.name(), "budget_exceeded");
                return;
            }
            try {
                syncService.probeClosedOrderForLatePayment(order, true);
                recordRunMetric("PROBE_" + status.name(), "ok");
            } catch (RuntimeException ex) {
                txService.advancePostCloseProbeTx(order, true);
                recordRunMetric("PROBE_" + status.name(), "retry_scheduled");
                log.warn("billing_post_close_probe_failed orderNo={} status={} type={}",
                        order.getOrderNo(), status.name(), ex.getClass().getSimpleName());
            }
        }
    }

    private void recordRunMetric(String phase, String outcome) {
        meterRegistry.counter("verse.billing.compensation.run.total",
                "phase", phase,
                "outcome", outcome).increment();
    }
}
