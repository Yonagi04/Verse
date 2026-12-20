package com.yonagi.verse.modules.billing.job;

import com.yonagi.verse.common.config.SchedulingConfig;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionNoticeMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingWebhookEventMapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 支付异步回调事件与订阅提醒历史归档清理定时任务（零 filesort 分批有界删除）。
 */
@Slf4j
@Component
public class BillingWebhookCleanupJob {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final List<String> CLEANABLE_STATUSES = List.of("PROCESSED", "IGNORED");

    private final BillingProperties properties;
    private final BillingWebhookEventMapper webhookEventMapper;
    private final BillingSubscriptionNoticeMapper noticeMapper;
    private final RedissonClient redissonClient;
    private final Clock clock = Clock.system(SHANGHAI);

    @Autowired
    public BillingWebhookCleanupJob(BillingProperties properties,
                                    BillingWebhookEventMapper webhookEventMapper,
                                    BillingSubscriptionNoticeMapper noticeMapper,
                                    RedissonClient redissonClient) {
        this.properties = properties;
        this.webhookEventMapper = webhookEventMapper;
        this.noticeMapper = noticeMapper;
        this.redissonClient = redissonClient;
    }

    /** 兼容既有 3 参单测构造器。 */
    public BillingWebhookCleanupJob(BillingProperties properties,
                                    BillingWebhookEventMapper webhookEventMapper,
                                    RedissonClient redissonClient) {
        this(properties, webhookEventMapper, null, redissonClient);
    }

    /** 每日凌晨 03:30（北京时间）分批清理超过保留期的已完结回调事件及终态订阅提醒记录。 */
    @Scheduled(cron = "0 30 3 * * ?", zone = "Asia/Shanghai", scheduler = SchedulingConfig.MAINTENANCE_SCHEDULER)
    public void cleanupExpiredEvents() {
        RLock lock;
        try {
            lock = redissonClient.getLock(RedisKeyConstant.BILLING_WEBHOOK_CLEANUP_LOCK_KEY);
        } catch (RuntimeException ex) {
            log.warn("billing_webhook_cleanup_lock_unavailable type={}", ex.getClass().getSimpleName());
            return;
        }
        boolean locked;
        try {
            locked = lock.tryLock(0L, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
        } catch (RuntimeException ex) {
            log.warn("billing_webhook_cleanup_lock_unavailable type={}", ex.getClass().getSimpleName());
            return;
        }
        if (locked) {
            try {
                int batchSize = Math.max(50, properties.getWebhookCleanup().getBatchSize());
                int maxRows = Math.max(batchSize, properties.getWebhookCleanup().getMaxRowsPerRun());
                try {
                    int retentionDays = Math.max(30, properties.getWebhookCleanup().getRetentionDays());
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
                            if (deleted <= 0) {
                                break;
                            }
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
                try {
                    cleanupExpiredSubscriptionNotices(batchSize, maxRows);
                } catch (RuntimeException ex) {
                    log.warn("billing_subscription_notice_cleanup_failed type={}", ex.getClass().getSimpleName(), ex);
                }
            } finally {
                // unlock 原子校验持锁线程，避免前置远程 isHeldByCurrentThread 异常逃逸 finally。
                try {
                    lock.unlock();
                } catch (RuntimeException ex) {
                    log.warn("billing_webhook_cleanup_unlock_failed", ex);
                }
            }
        }
    }

    private void cleanupExpiredSubscriptionNotices(int batchSize, int maxRows) {
        if (noticeMapper == null) {
            return;
        }
        int noticeRetentionDays = Math.max(30, properties.getAutoRenew().getNoticeRetentionDays());
        LocalDateTime cutoff = LocalDateTime.now(clock).minusDays(noticeRetentionDays);
        int deletedTotal = 0;
        while (deletedTotal < maxRows) {
            int remaining = Math.min(batchSize, maxRows - deletedTotal);
            List<Long> ids = noticeMapper.selectExpiredTerminalIds(cutoff, remaining);
            if (ids == null || ids.isEmpty()) {
                break;
            }
            int deleted = noticeMapper.deleteByIds(ids);
            if (deleted <= 0) {
                break;
            }
            deletedTotal += deleted;
            if (ids.size() < remaining) {
                break;
            }
        }
        if (deletedTotal > 0) {
            log.info("billing_subscription_notice_cleanup_completed deleted={} cutoff={}", deletedTotal, cutoff);
        }
    }
}
