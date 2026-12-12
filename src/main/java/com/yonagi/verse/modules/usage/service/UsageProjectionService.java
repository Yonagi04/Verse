package com.yonagi.verse.modules.usage.service;

import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageHourlyAggMapper;
import com.yonagi.verse.modules.usage.api.ReconciliationSwitchPort;
import com.yonagi.verse.modules.usage.api.UsageProjectionPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

/** 用量小时投影实现，删除并重建绝对值以保证幂等。 */
@Service
@RequiredArgsConstructor
public class UsageProjectionService implements UsageProjectionPort {
    private final TokenUsageHourlyAggMapper mapper;
    private ReconciliationSwitchPort reconciliation;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReconciliationTracking(ReconciliationSwitchPort tracking) {
        this.reconciliation = tracking;
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void rebuild(LocalDateTime from, LocalDateTime to) {
        if (from == null || to == null || !from.isBefore(to)) {
            throw new IllegalArgumentException("用量投影时间范围不合法");
        }
        if (mapper.lockProjection() == null) throw new IllegalStateException("缺少统计投影锁初始化行");
        mapper.deleteRange(from, to);
        if (reconciliation != null && reconciliation.enabled()) {
            mapper.rebuildEffectiveRange(null, from, to);
        } else {
            mapper.rebuildRange(from, to);
        }
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void rebuildTenantHour(Long tenantId, LocalDateTime hour) {
        if (tenantId == null || hour == null || !hour.equals(hour.truncatedTo(ChronoUnit.HOURS))) {
            throw new IllegalArgumentException("租户及整点小时不能为空");
        }
        if (mapper.lockProjection() == null) {
            throw new IllegalStateException("缺少统计投影锁初始化行");
        }
        mapper.deleteTenantHour(tenantId, hour);
        mapper.rebuildEffectiveRange(tenantId, hour, hour.plusHours(1));
    }
}
