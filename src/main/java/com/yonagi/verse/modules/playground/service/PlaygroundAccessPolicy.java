package com.yonagi.verse.modules.playground.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.playground.domain.PlaygroundErrorCodeEnum;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.playground.infra.entity.PlaygroundWorkspaceDO;
import com.yonagi.verse.modules.playground.infra.mapper.PlaygroundWorkspaceMapper;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Playground 身份、功能与工作区读取资格；缓存和业务入口共用。 */
@Component
@RequiredArgsConstructor
public class PlaygroundAccessPolicy {
    private final TenantAccessPort tenants;
    private final PlaygroundWorkspaceMapper workspaces;
    public TenantAccessPort.TenantSnapshot requireTenant(UserContext actor, Long tenantId) {
        if (actor == null || actor.getApiKeyId() != null || actor.getUserId() == null
                || tenantId == null || !tenantId.equals(actor.getCurrentTenantId()))
            throw new ClientException(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH);
        return tenants.requireContext(actor, tenantId);
    }
    public TenantAccessPort.TenantSnapshot requireEnabled(UserContext actor, Long tenantId) {
        TenantAccessPort.TenantSnapshot tenant = requireTenant(actor, tenantId);
        if (!Integer.valueOf(1).equals(tenant.playgroundEnabled())) throw new ClientException(PlaygroundErrorCodeEnum.DISABLED);
        return tenant;
    }

    /** 仅用于 PRESET 写事务首位锁租户行，避免与 fork 的工作区锁倒置。 */
    public TenantAccessPort.TenantSnapshot lockEnabledForUpdate(UserContext actor, Long tenantId) {
        if (actor == null || actor.getApiKeyId() != null || actor.getUserId() == null
                || tenantId == null || !tenantId.equals(actor.getCurrentTenantId())) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH);
        }
        TenantAccessPort.TenantSnapshot locked = tenants.lockActiveTenantForUpdate(tenantId);
        tenants.requireContext(actor, tenantId);
        if (!Integer.valueOf(1).equals(locked.playgroundEnabled())) {
            throw new ClientException(PlaygroundErrorCodeEnum.DISABLED);
        }
        return locked;
    }
    public PlaygroundWorkspaceDO requireWorkspace(UserContext actor, Long tenantId, Long workspaceId) {
        PlaygroundWorkspaceDO workspace = findOwnedWorkspace(actor, tenantId, workspaceId);
        if (workspace == null) throw new ClientException(PlaygroundErrorCodeEnum.SESSION_NOT_FOUND);
        return workspace;
    }
    /** 查询分类允许短期保存空结果，归属约束仍与业务读取共用。 */
    public PlaygroundWorkspaceDO findOwnedWorkspace(UserContext actor, Long tenantId, Long workspaceId) {
        return workspaces.selectOne(Wrappers.lambdaQuery(PlaygroundWorkspaceDO.class)
                .eq(PlaygroundWorkspaceDO::getWorkspaceId, workspaceId).eq(PlaygroundWorkspaceDO::getTenantId, tenantId)
                .eq(PlaygroundWorkspaceDO::getOwnerUserId, actor.getUserId()).eq(PlaygroundWorkspaceDO::getDelFlag, 0));
    }
}
