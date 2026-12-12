package com.yonagi.verse.modules.usage.infra.adapter;

import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageHourlyAggMapper;
import com.yonagi.verse.modules.usage.infra.mapper.UsageCleanupMapper;
import com.yonagi.verse.modules.identity.api.UsageProjectionLockPort;
import com.yonagi.verse.modules.identity.api.UserClosedBatchCleaner;
import com.yonagi.verse.modules.usage.service.UserModelUsageCleanupService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 用量域对账号注销投影锁与分批清理端口的实现。
 */
@Component
@RequiredArgsConstructor
public class UsageAccountCleanupAdapter implements UsageProjectionLockPort, UserClosedBatchCleaner {

    private static final int BATCH_SIZE = 500;

    private final UsageCleanupMapper usage;
    private final TokenUsageHourlyAggMapper projection;
    private final UserModelUsageCleanupService modelUsageCleanup;

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void requireProjectionLock() {
        if (projection.lockProjection() == null) {
            throw new IllegalStateException("缺少统计投影锁初始化行");
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public boolean cleanBatch(Long userId) {
        var ids = usage.selectUsageIds(userId, BATCH_SIZE);
        if (!ids.isEmpty()) {
            usage.deleteCosts(ids);
            usage.deleteUsage(userId, ids);
        }
        int hourly = usage.deleteHourlyBatch(userId, BATCH_SIZE);
        int pending = usage.deleteOutboxBatch(userId, BATCH_SIZE);
        boolean modelUsagePending = modelUsageCleanup.cleanBatch(userId);
        return ids.size() == BATCH_SIZE || hourly == BATCH_SIZE || pending == BATCH_SIZE || modelUsagePending;
    }
}
