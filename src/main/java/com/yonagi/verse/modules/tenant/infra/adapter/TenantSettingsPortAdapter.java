package com.yonagi.verse.modules.tenant.infra.adapter;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantSettingsPort;
import com.yonagi.verse.modules.tenant.api.TenantSettingsRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantSettingsUpdateReqDTO;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import com.yonagi.verse.modules.tenant.service.TenantSettingsService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 租户基础设置与排他锁端口适配器，封装对租户设置服务与租户表 Mapper 的跨模块协同。
 */
@Component
@RequiredArgsConstructor
public class TenantSettingsPortAdapter implements TenantSettingsPort {

    private final TenantMapper tenantMapper;
    private final UserTenantMapper userTenantMapper;
    private final TenantSettingsService tenantSettingsService;

    @Override
    public LockedTenantSettings lockTenantForSettings(Long userId, Long tenantId, boolean requireAdmin) {
        TenantDO tenant = tenantMapper.selectActiveTenantForUpdate(tenantId);
        if (tenant == null || userTenantMapper.lockActiveJoiningUser(userId) == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
        UserTenantDO member = userTenantMapper.selectActiveMembershipForUpdate(userId, tenantId);
        if (member == null || (requireAdmin && !RoleEnum.valueOf(member.getRole()).isAdmin())) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
        return new LockedTenantSettings(
                tenant.getTenantId(),
                tenant.getType(),
                TenantPlanPolicy.effectiveTier(tenant.getType(), tenant.getPlanTier()),
                tenant.getSettingsVersion(),
                tenant.getPlaygroundEnabled(),
                member.getRole());
    }

    @Override
    public LockedTenantSettingsOpenApi lockTenantForSettingsOpenApi(Long userId, Long tenantId, boolean requireAdmin) {
        TenantDO tenant = tenantMapper.selectActiveTenantForUpdate(tenantId);
        if (tenant == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST);
        }
        if (userTenantMapper.lockActiveJoiningUser(userId) == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        UserTenantDO member = userTenantMapper.selectActiveMembershipForUpdate(userId, tenantId);
        if (member == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        }
        if (requireAdmin && !RoleEnum.valueOf(member.getRole()).isAdmin()) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
        return new LockedTenantSettingsOpenApi(
                tenant.getTenantId(),
                tenant.getName(),
                tenant.getType(),
                TenantPlanPolicy.effectiveTier(tenant.getType(), tenant.getPlanTier()),
                tenant.getSettingsVersion(),
                tenant.getPlaygroundEnabled(),
                member.getRole());
    }

    @Override
    public TenantSettingsRespDTO getSettings(Long userId, Long tenantId) {
        return tenantSettingsService.getSettings(userId, tenantId);
    }

    @Override
    public TenantSettingsRespDTO updateSettings(Long userId, Long tenantId, TenantSettingsUpdateReqDTO request) {
        return tenantSettingsService.updateSettings(userId, tenantId, request);
    }

    @Override
    public void bumpSettingsVersion(Long tenantId, long expectedVersion, long nextVersion) {
        tenantMapper.update(Wrappers.lambdaUpdate(TenantDO.class)
                .eq(TenantDO::getTenantId, tenantId)
                .eq(TenantDO::getSettingsVersion, expectedVersion)
                .set(TenantDO::getSettingsVersion, nextVersion));
    }
}
