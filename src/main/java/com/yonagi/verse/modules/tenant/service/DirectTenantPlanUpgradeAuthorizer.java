package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.api.TenantPlanUpgradeAuthorizationPort;
import com.yonagi.verse.modules.tenant.infra.config.TenantPlanProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Phase 1 默认直连升级授权实现：依据环境配置决定是否允许无支付直接升级。
 */
@Component
@RequiredArgsConstructor
public class DirectTenantPlanUpgradeAuthorizer implements TenantPlanUpgradeAuthorizationPort {

    private final TenantPlanProperties properties;

    @Override
    public void authorizeUpgrade(Long tenantId, Long operatorId,
                                 TenantPlanTier currentPlan, TenantPlanTier targetPlan,
                                 String billingCycle) {
        if (!properties.isDirectUpgradeEnabled()) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_DIRECT_UPGRADE_DISABLED);
        }
    }
}
