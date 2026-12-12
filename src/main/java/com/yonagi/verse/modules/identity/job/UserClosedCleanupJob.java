package com.yonagi.verse.modules.identity.job;

import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.service.UserAccountCleanupService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.yonagi.verse.common.config.SchedulingConfig;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 按有界批次补齐升级前已注销账号的清理任务；已完成或已暂存的不重复补发。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class UserClosedCleanupJob {
    private final UserMapper users;
    private final UserAccountCleanupService cleanup;
    // fixedDelay串行推进游标；等待长期政策的账号不能让后续历史账号永久饥饿。
    private long afterUserId;

    @Scheduled(fixedDelayString = "${verse.async.user-cleanup.backfill-delay-ms:60000}",
            scheduler = SchedulingConfig.MAINTENANCE_SCHEDULER)
    public void backfill() {
        java.util.List<Long> candidates = users.selectUnscheduledClosedUsers(100, afterUserId);
        if (candidates.isEmpty()) {
            afterUserId = 0L;
        }
        for (Long userId : candidates) {
            afterUserId = userId;
            try {
                cleanup.enqueueHistorical(userId);
            } catch (RuntimeException error) {
                log.error("[user-cleanup] 历史账号任务暂存失败: userId={}", userId, error);
            }
        }
    }
}
