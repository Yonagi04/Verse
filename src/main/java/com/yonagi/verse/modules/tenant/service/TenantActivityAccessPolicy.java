package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.common.cache.QueryAccessPolicy;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 动态读取实时检查套餐权益与开关，不缓存访问资格。 */
@Component
@RequiredArgsConstructor
public class TenantActivityAccessPolicy implements QueryAccessPolicy {
    private final TenantAccessPolicy tenants;

    public TenantDO requireReadable(Long userId, Long tenantId) {
        return tenants.requireMemberEntity(userId, tenantId);
    }

    public TenantDO requireRecording(Long userId, Long tenantId) {
        TenantDO tenant = requireReadable(userId, tenantId);
        if (!TenantPlanPolicy.resolve(tenant.getType(), tenant.getPlanTier()).activityRecordingEnabled()) {
            throw new ClientException("当前方案不支持查看租户动态，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        if (!Integer.valueOf(1).equals(tenant.getActivityRecordingEnabled())) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ACTIVITY_RECORDING_DISABLED);
        }
        return tenant;
    }

    @Override
    public void check(Object[] args) {
        requireRecording((Long) args[0], (Long) args[1]);
    }
}
