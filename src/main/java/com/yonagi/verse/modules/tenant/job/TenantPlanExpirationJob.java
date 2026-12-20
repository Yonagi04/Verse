package com.yonagi.verse.modules.tenant.job;

import com.yonagi.verse.common.config.SchedulingConfig;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.tenant.infra.config.TenantPlanProperties;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.service.TenantPlanExpirationService;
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
 * 团队租户付费套餐到期自动降级定时作业。
 *
 * <p>采用 MySQL 8 行值键集游标分页扫描 {@code plan_effective_expire_at <= cutoff}，
 * 搭配 12s 墙钟预算与单实例分布式互斥锁，彻底杜绝队头饥饿与全表扫描。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TenantPlanExpirationJob {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final TenantPlanProperties planProperties;
    private final TenantMapper tenantMapper;
    private final TenantPlanExpirationService expirationService;
    private final RedissonClient redissonClient;
    private final Clock clock = Clock.system(SHANGHAI);
    private volatile LocalDateTime resumeCursorExpireAt;
    private volatile Long resumeCursorTenantId;

    /** 定时扫描超期付费团队租户并按序降级为免费版。 */
    @Scheduled(fixedDelayString = "${verse.tenant.plan.expiration-fixed-delay-ms:60000}",
            scheduler = SchedulingConfig.MAINTENANCE_SCHEDULER)
    public void runExpirationScan() {
        if (!planProperties.isExpirationEnabled()) {
            return;
        }
        RLock lock;
        try {
            lock = redissonClient.getLock(RedisKeyConstant.TENANT_PLAN_EXPIRATION_LOCK_KEY);
        } catch (RuntimeException ex) {
            log.warn("tenant_plan_expiration_lock_unavailable type={}", ex.getClass().getSimpleName());
            return;
        }
        boolean locked;
        try {
            locked = lock.tryLock(0L, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
        } catch (RuntimeException ex) {
            log.warn("tenant_plan_expiration_lock_unavailable type={}", ex.getClass().getSimpleName());
            return;
        }
        if (locked) {
            try {
                executeScanWithinBudget();
            } finally {
                // unlock 原子校验持锁线程，避免前置远程 isHeldByCurrentThread 异常逃逸 finally。
                try {
                    lock.unlock();
                } catch (RuntimeException ex) {
                    log.warn("tenant_plan_expiration_unlock_failed", ex);
                }
            }
        }
    }

    private void executeScanWithinBudget() {
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(1000L, planProperties.getExpirationRunBudgetMs()));
        int batchSize = Math.max(1, planProperties.getExpirationBatchSize());
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime cutoff = now.minusMinutes(Math.max(0, planProperties.getExpirationBufferMinutes()));

        LocalDateTime cursorExpireAt = resumeCursorExpireAt;
        Long cursorTenantId = resumeCursorTenantId;
        if (cursorExpireAt != null && cursorExpireAt.isAfter(cutoff)) {
            cursorExpireAt = null;
            cursorTenantId = null;
        }

        while (System.nanoTime() < deadlineNanos) {
            List<TenantDO> batch = cursorExpireAt == null
                    ? tenantMapper.selectDueForExpirationFirstPage(cutoff, batchSize)
                    : tenantMapper.selectDueForExpirationAfterCursor(cutoff, cursorExpireAt, cursorTenantId, batchSize);
            if (batch == null || batch.isEmpty()) {
                resumeCursorExpireAt = null;
                resumeCursorTenantId = null;
                return;
            }
            for (TenantDO candidate : batch) {
                if (System.nanoTime() >= deadlineNanos) {
                    resumeCursorExpireAt = cursorExpireAt;
                    resumeCursorTenantId = cursorTenantId;
                    return;
                }
                cursorExpireAt = TenantPlanExpirationService.computeEffectiveExpireAt(
                        candidate.getPlanExpireAt(), candidate.getPlanGraceUntil());
                cursorTenantId = candidate.getTenantId();
                try {
                    expirationService.processExpiredCandidate(candidate);
                } catch (RuntimeException ex) {
                    log.warn("tenant_plan_expiration_item_failed tenantId={} type={}",
                            candidate.getTenantId(), ex.getClass().getSimpleName(), ex);
                }
            }
            if (batch.size() < batchSize || cursorExpireAt == null || cursorTenantId == null) {
                resumeCursorExpireAt = null;
                resumeCursorTenantId = null;
                return;
            }
        }
        resumeCursorExpireAt = cursorExpireAt;
        resumeCursorTenantId = cursorTenantId;
    }
}
