package com.yonagi.verse.modules.billing.job;

import com.yonagi.verse.common.config.SchedulingConfig;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.mapper.BillingWebhookEventMapper;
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
 * 支付异步回调事件历史归档清理定时任务（按单状态等值走 {@code idx_status_create_id}，零 filesort 分批有界删除）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BillingWebhookCleanupJob {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final List<String> CLEANABLE_STATUSES = List.of("PROCESSED", "IGNORED");

    private final BillingProperties properties;
    private final BillingWebhookEventMapper webhookEventMapper;
    private final RedissonClient redissonClient;
    private final Clock clock = Clock.system(SHANGHAI);

    /** 每日凌晨 03:30 分批清理超过保留期的已完结回调事件。 */
    @Scheduled(cron = "0 30 3 * * ?", scheduler = SchedulingConfig.MAINTENANCE_SCHEDULER)
    public void cleanupExpiredEvents() {
        RLock lock = redissonClient.getLock(RedisKeyConstant.BILLING_WEBHOOK_CLEANUP_LOCK_KEY);
        boolean locked = false;
        try {
            try {
                locked = lock.tryLock(0L, TimeUnit.SECONDS);
            } catch (RuntimeException ex) {
                log.warn("billing_webhook_cleanup_lock_unavailable type={}", ex.getClass().getSimpleName());
                return;
            }
            if (!locked) {
                return;
            }
            try {
                int retentionDays = Math.max(30, properties.getWebhookCleanup().getRetentionDays());
                int batchSize = Math.max(50, properties.getWebhookCleanup().getBatchSize());
                int maxRows = Math.max(batchSize, properties.getWebhookCleanup().getMaxRowsPerRun());
                LocalDateTime cutoff = LocalDateTime.now(clock).minusDays(retentionDays);
                int deletedTotal = 0;

                for (String status : CLEANABLE_STATUSES) {
                    while (deletedTotal < maxRows) {
                        int remaining = Math.min(batchSize, maxRows - deletedTotal);
                        List<Long> ids = webhookEventMapper.selectExpiredIdsByStatus(status, cutoff, remaining);
                        if (ids == null || ids.isEmpty()) {
                            break;
                        }
                        int deleted = webhookEventMapper.deleteByIds(ids);
                        deletedTotal += deleted;
                        if (ids.size() < remaining) {
                            break;
                        }
                    }
                }
                if (deletedTotal > 0) {
                    log.info("billing_webhook_cleanup_completed deleted={} cutoff={}", deletedTotal, cutoff);
                }
            } catch (RuntimeException ex) {
                log.warn("billing_webhook_cleanup_failed type={}", ex.getClass().getSimpleName(), ex);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked) {
                try {
                    // unlock 原子校验持锁线程，避免前置远程 isHeldByCurrentThread 异常逃逸 finally。
                    lock.unlock();
                } catch (RuntimeException ex) {
                    log.warn("billing_webhook_cleanup_unlock_failed", ex);
                }
            }
        }
    }
}
