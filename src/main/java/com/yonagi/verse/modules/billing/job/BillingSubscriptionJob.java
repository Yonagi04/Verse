package com.yonagi.verse.modules.billing.job;

import com.yonagi.verse.common.config.SchedulingConfig;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionSchedulePolicy;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.service.BillingRemoteUnbindExecutor;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionNoticeService;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionRenewalExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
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
 * 月付自动续费订阅统一有界定时调度作业（运行于 {@code maintenanceScheduler}，单实例锁 + 12s 墙钟预算）。
 *
 * <p>严格按资金安全与防饥饿优先级分 6 阶段执行，并在每次远程外呼前后均复核墙钟预算：
 * <ol>
 *     <li>远程解绑失败补偿（{@code pending_remote_unbind = 1}，止损防继续误扣）；</li>
 *     <li>宽限期 12h 重试（按渠道隔离扫描：Stripe 全天 24h、支付宝白天 08:00–21:30，零跨渠道饥饿）；</li>
 *     <li>支付宝 {@code ACTIVE} 白天到点自动代扣；</li>
 *     <li>{@code PENDING_SIGN} 签约对账兜底；</li>
 *     <li>T-7 站内信与 T-3 邮件+短信续费前提醒（显式推进 {@code next_notice_at}，零队头饥饿）；</li>
 *     <li>{@code PENDING} 通知退避补偿重试。</li>
 * </ol></p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BillingSubscriptionJob {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final BillingProperties properties;
    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingRemoteUnbindExecutor remoteUnbindExecutor;
    private final BillingSubscriptionRenewalExecutor renewalExecutor;
    private final BillingSubscriptionNoticeService noticeService;
    private final RedissonClient redissonClient;
    private final MeterRegistry meterRegistry;
    private final Clock clock = Clock.system(SHANGHAI);

    /** 每 30 秒执行一轮有界自动续费调度。 */
    @Scheduled(fixedDelayString = "${verse.billing.auto-renew.job-fixed-delay-ms:30000}",
            scheduler = SchedulingConfig.MAINTENANCE_SCHEDULER)
    public void runSubscriptionCycle() {
        if (!properties.getAutoRenew().isJobEnabled()) {
            return;
        }
        RLock lock;
        try {
            lock = redissonClient.getLock(RedisKeyConstant.BILLING_SUBSCRIPTION_JOB_LOCK_KEY);
        } catch (RuntimeException ex) {
            log.warn("billing_subscription_job_lock_unavailable type={}", ex.getClass().getSimpleName());
            return;
        }
        long startNanos = System.nanoTime();
        boolean locked;
        try {
            locked = lock.tryLock(0L, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
        } catch (RuntimeException ex) {
            log.warn("billing_subscription_job_lock_unavailable type={}", ex.getClass().getSimpleName());
            return;
        }
        if (locked) {
            try {
                long deadlineNanos = startNanos
                        + TimeUnit.MILLISECONDS.toNanos(Math.max(1000L, properties.getAutoRenew().getRunBudgetMs()));
                int batchSize = Math.max(1, properties.getAutoRenew().getBatchSize());
                int noticeBatchSize = Math.max(1, properties.getAutoRenew().getNoticeBatchSize());
                LocalDateTime now = LocalDateTime.now(clock);

                runRemoteUnbindPhase(now, batchSize, deadlineNanos);
                runStripePastDuePhase(now, batchSize, deadlineNanos);
                // I-12：支付宝 PAST_DUE 全天扫描以便 72h 宽限期满即时终结（实际扣款调用由执行器限制在 08:00-21:30 白天窗）。
                runAlipayPastDuePhase(now, batchSize, deadlineNanos);
                if (BillingSubscriptionSchedulePolicy.isWithinAlipayDaytimeWindow(now)) {
                    runAlipayActiveDuePhase(now, batchSize, deadlineNanos);
                }
                runPendingSignReconcilePhase(now, batchSize, deadlineNanos);
                runPreRenewalNoticePhase(now, noticeBatchSize, deadlineNanos);
                if (System.nanoTime() < deadlineNanos) {
                    noticeService.retryPendingNotices(noticeBatchSize, deadlineNanos);
                }
            } finally {
                // I-12：先安全释放锁再记录监控指标，避免监控异常泄漏锁及未获锁噪声样本；
                // unlock 原子校验持锁线程，避免前置远程 isHeldByCurrentThread 异常逃逸 finally。
                try {
                    lock.unlock();
                } catch (RuntimeException ex) {
                    log.warn("billing_subscription_job_unlock_failed", ex);
                }
                try {
                    Timer.builder("verse.billing.subscription.job.duration")
                            .register(meterRegistry)
                            .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
                } catch (RuntimeException ex) {
                    log.warn("billing_subscription_job_metric_failed", ex);
                }
            }
        }
    }

    private void runRemoteUnbindPhase(LocalDateTime now, int batchSize, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return;
        }
        List<BillingSubscriptionDO> due = subscriptionMapper.selectDueForRemoteUnbind(now, batchSize);
        if (due == null) {
            return;
        }
        for (BillingSubscriptionDO sub : due) {
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
            try {
                remoteUnbindExecutor.executeUnbind(sub);
            } catch (RuntimeException ex) {
                log.warn("billing_sub_job_remote_unbind_failed subNo={}", sub.getSubscriptionNo(), ex);
            }
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
        }
    }

    private void runStripePastDuePhase(LocalDateTime now, int batchSize, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return;
        }
        List<BillingSubscriptionDO> due = subscriptionMapper.selectDueForRetryByProvider(
                BillingSubscriptionStatus.PAST_DUE.name(), PaymentProviderType.STRIPE.name(), now, batchSize);
        if (due == null) {
            return;
        }
        for (BillingSubscriptionDO sub : due) {
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
            try {
                renewalExecutor.executeStripePastDueRetry(sub);
            } catch (RuntimeException ex) {
                log.warn("billing_sub_job_stripe_retry_failed subNo={}", sub.getSubscriptionNo(), ex);
            }
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
        }
    }

    private void runAlipayPastDuePhase(LocalDateTime now, int batchSize, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return;
        }
        List<BillingSubscriptionDO> due = subscriptionMapper.selectDueForRetryByProvider(
                BillingSubscriptionStatus.PAST_DUE.name(), PaymentProviderType.ALIPAY.name(), now, batchSize);
        if (due == null) {
            return;
        }
        for (BillingSubscriptionDO sub : due) {
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
            try {
                renewalExecutor.executeAlipayRenewal(sub);
            } catch (RuntimeException ex) {
                log.warn("billing_sub_job_alipay_past_due_failed subNo={}", sub.getSubscriptionNo(), ex);
            }
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
        }
    }

    private void runAlipayActiveDuePhase(LocalDateTime now, int batchSize, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return;
        }
        List<BillingSubscriptionDO> due = subscriptionMapper.selectDueForRetryByProvider(
                BillingSubscriptionStatus.ACTIVE.name(), PaymentProviderType.ALIPAY.name(), now, batchSize);
        if (due == null) {
            return;
        }
        for (BillingSubscriptionDO sub : due) {
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
            try {
                renewalExecutor.executeAlipayRenewal(sub);
            } catch (RuntimeException ex) {
                log.warn("billing_sub_job_alipay_active_failed subNo={}", sub.getSubscriptionNo(), ex);
            }
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
        }
    }

    private void runPendingSignReconcilePhase(LocalDateTime now, int batchSize, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return;
        }
        for (PaymentProviderType provider : List.of(PaymentProviderType.ALIPAY, PaymentProviderType.STRIPE)) {
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
            List<BillingSubscriptionDO> due = subscriptionMapper.selectDueForRetryByProvider(
                    BillingSubscriptionStatus.PENDING_SIGN.name(), provider.name(), now, batchSize);
            if (due == null) {
                continue;
            }
            for (BillingSubscriptionDO sub : due) {
                if (System.nanoTime() >= deadlineNanos) {
                    return;
                }
                try {
                    renewalExecutor.reconcilePendingSign(sub);
                } catch (RuntimeException ex) {
                    log.warn("billing_sub_job_pending_sign_failed subNo={}", sub.getSubscriptionNo(), ex);
                }
                if (System.nanoTime() >= deadlineNanos) {
                    return;
                }
            }
        }
    }

    private void runPreRenewalNoticePhase(LocalDateTime now, int batchSize, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return;
        }
        List<BillingSubscriptionDO> due = subscriptionMapper.selectDueForNotice(now, batchSize);
        if (due == null) {
            return;
        }
        for (BillingSubscriptionDO sub : due) {
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
            try {
                noticeService.processDuePreRenewalNotice(sub);
            } catch (RuntimeException ex) {
                log.warn("billing_sub_job_notice_failed subNo={}", sub.getSubscriptionNo(), ex);
            }
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
        }
    }
}
