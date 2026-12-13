package com.yonagi.verse.modules.budget.service;

import com.yonagi.verse.modules.budget.infra.entity.TenantCostBudgetDO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

/**
 * 预算域统一的租户套餐权益裁决器，覆盖实时放行、告警捕获、异步派发复核与自动对账全链路。
 */
@Component
@RequiredArgsConstructor
public class TenantPlanBudgetPolicy {

    private final TenantAccessPort tenantAccess;

    /** 读取指定租户当前生效的套餐权益快照。 */
    public TenantPlanEntitlement entitlement(Long tenantId) {
        return tenantAccess.requireActiveTenant(tenantId).entitlement();
    }

    /** 判断租户级预算在当前套餐下是否允许生效。 */
    public boolean isTenantBudgetEffective(TenantCostBudgetDO config) {
        return Boolean.TRUE.equals(config.getCostLimitEnabled())
                && entitlement(config.getTenantId()).tenantCostLimitEnabled();
    }

    /** 按当前套餐允许周期裁剪租户级预算限额（未授权周期返回 {@code null}）。 */
    public BigDecimal effectiveTenantLimit(TenantCostBudgetDO config, String periodType) {
        if (!entitlement(config.getTenantId()).isTenantCostPeriodAllowed(periodType)) {
            return null;
        }
        return TenantCostBudgetLedger.limit(config, periodType);
    }

    /** 判断当前套餐是否开放成本阈值预警（免费版仅支持达限站内通知，标准版及以上开放阈值预警）。 */
    public boolean isThresholdWarningAllowed(Long tenantId) {
        return entitlement(tenantId).externalAlertEnabled();
    }

    /** 按当前套餐白名单过滤告警渠道。 */
    public List<String> filterAlertChannels(Long tenantId, List<String> channels) {
        if (channels == null || channels.isEmpty()) {
            return List.of();
        }
        TenantPlanEntitlement entitlement = entitlement(tenantId);
        return channels.stream().filter(entitlement::isAlertChannelAllowed).toList();
    }

    /** 判断指定告警渠道在当前套餐下是否允许外发。 */
    public boolean isAlertChannelAllowed(Long tenantId, String channel) {
        return entitlement(tenantId).isAlertChannelAllowed(channel);
    }

    /** 判断当前套餐是否允许写入租户动态记录。 */
    public boolean isActivityRecordingAllowed(Long tenantId) {
        return entitlement(tenantId).activityRecordingEnabled();
    }

    /** 判断当前套餐是否启用自动对账批次与案例管理。 */
    public boolean isReconciliationEnabled(Long tenantId) {
        return entitlement(tenantId).reconciliationEnabled();
    }
}
