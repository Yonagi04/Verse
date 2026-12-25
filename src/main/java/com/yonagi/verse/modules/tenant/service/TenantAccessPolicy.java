package com.yonagi.verse.modules.tenant.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 租户读取资格的权威实现，跨当前租户读取由调用业务决定。 */
@Component
@RequiredArgsConstructor
public class TenantAccessPolicy implements TenantAccessPort {
    private final TenantMapper tenants;
    private final UserTenantMapper memberships;

    public TenantDO activeTenant(Long tenantId) {
        if (tenantId == null) throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        TenantDO tenant = tenants.selectOne(Wrappers.lambdaQuery(TenantDO.class)
                .eq(TenantDO::getTenantId, tenantId).eq(TenantDO::getStatus, 1).eq(TenantDO::getDelFlag, 0));
        if (tenant == null) throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST);
        return tenant;
    }

    /** 仅用于事务内权限校验，必须在获取用户、成员或预算锁之前调用。 */
    public TenantDO lockActiveTenantForShareEntity(Long tenantId) {
        if (tenantId == null) throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        TenantDO tenant = tenants.selectActiveTenantForShare(tenantId);
        if (tenant == null) throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST);
        return tenant;
    }

    /** 仅用于事务内配额/状态写锁，必须作为事务的第一把锁获取。 */
    public TenantDO lockActiveTenantForUpdateEntity(Long tenantId) {
        if (tenantId == null) throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        TenantDO tenant = tenants.selectActiveTenantForUpdate(tenantId);
        if (tenant == null) throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST);
        return tenant;
    }

    public UserTenantDO membership(Long userId, Long tenantId) {
        if (userId == null) throw new ClientException(TenantErrorCodeEnum.USER_ID_IS_NULL);
        if (tenantId == null) throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        UserTenantDO relation = memberships.selectOne(Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getUserId, userId).eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt).in(UserTenantDO::getRole, "MEMBER", "ADMIN", "SUPER_ADMIN"));
        if (relation == null) throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        return relation;
    }

    @Override
    public void requireAdmin(Long userId, Long tenantId) {
        requireAdminEntity(userId, tenantId);
    }

    /** 校验租户启用且用户为有效管理员（遵循 存在->成员->管理员 顺序防枚举）。 */
    public TenantDO requireAdminEntity(Long userId, Long tenantId) {
        TenantDO tenant = activeTenant(tenantId);
        UserTenantDO relation = membership(userId, tenantId);
        if (!com.yonagi.verse.common.enums.RoleEnum.valueOf(relation.getRole()).isAdmin()) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
        return tenant;
    }

    public TenantDO requireMemberEntity(Long userId, Long tenantId) {
        TenantDO tenant = activeTenant(tenantId);
        membership(userId, tenantId);
        return tenant;
    }

    public TenantDO requireContextEntity(UserContext actor, Long tenantId) {
        if (actor == null) throw new ClientException(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH);
        TenantDO tenant = activeTenant(tenantId);
        UserTenantDO relation = membership(actor.getUserId(), tenantId);
        if (actor.getRole() != null && !actor.getRole().equals(relation.getRole()))
            throw new ClientException(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH);
        return tenant;
    }

    public TenantDO requireTeamMemberEntity(Long userId, Long tenantId) {
        // 先验租户存在与成员关系，再验 TEAM 类型，杜绝通过 403/404 枚举他人个人租户。
        TenantDO tenant = requireMemberEntity(userId, tenantId);
        if (!"TEAM".equals(tenant.getType())) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
        return tenant;
    }

    /** 校验团队租户启用且用户为有效管理员，严格遵循 存在->成员->团队->管理员 顺序防枚举。 */
    public TenantDO requireTeamAdminEntity(Long userId, Long tenantId, TenantErrorCodeEnum notTeamError) {
        TenantDO tenant = activeTenant(tenantId);
        UserTenantDO relation = membership(userId, tenantId);
        if (!"TEAM".equals(tenant.getType())) {
            throw new ClientException(notTeamError == null ? TenantErrorCodeEnum.TENANT_PERMISSION_DENIED : notTeamError);
        }
        if (!com.yonagi.verse.common.enums.RoleEnum.valueOf(relation.getRole()).isAdmin()) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
        return tenant;
    }

    public TenantDO requireTeamAdminEntity(Long userId, Long tenantId) {
        return requireTeamAdminEntity(userId, tenantId, TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
    }

    public TenantDO requireTeamEntity(Long tenantId, TenantErrorCodeEnum errorCode) {
        TenantDO tenant = activeTenant(tenantId);
        if (!"TEAM".equals(tenant.getType())) throw new ClientException(errorCode);
        return tenant;
    }

    @Override
    public TenantSnapshot requireActiveTenant(Long tenantId) {
        return toSnapshot(activeTenant(tenantId));
    }

    @Override
    public TenantSnapshot lockActiveTenantForShare(Long tenantId) {
        return toSnapshot(lockActiveTenantForShareEntity(tenantId));
    }

    @Override
    public TenantSnapshot lockActiveTenantForUpdate(Long tenantId) {
        return toSnapshot(lockActiveTenantForUpdateEntity(tenantId));
    }

    @Override
    public TenantMembershipSnapshot requireMembership(Long userId, Long tenantId) {
        return toMembershipSnapshot(membership(userId, tenantId));
    }

    @Override
    public TenantSnapshot requireMember(Long userId, Long tenantId) {
        return toSnapshot(requireMemberEntity(userId, tenantId));
    }

    @Override
    public TenantSnapshot requireContext(UserContext actor, Long tenantId) {
        return toSnapshot(requireContextEntity(actor, tenantId));
    }

    @Override
    public TenantSnapshot requireTeamMember(Long userId, Long tenantId) {
        return toSnapshot(requireTeamMemberEntity(userId, tenantId));
    }

    @Override
    public TenantSnapshot requireTeamAdmin(Long userId, Long tenantId, TenantErrorCodeEnum notTeamError) {
        return toSnapshot(requireTeamAdminEntity(userId, tenantId, notTeamError));
    }

    @Override
    public TenantSnapshot requireTeam(Long tenantId, TenantErrorCodeEnum errorCode) {
        return toSnapshot(requireTeamEntity(tenantId, errorCode));
    }

    public static TenantSnapshot toSnapshot(TenantDO tenant) {
        TenantPlanTier effectiveTier = TenantPlanPolicy.effectiveTier(tenant.getType(), tenant.getPlanTier());
        Long planVersion = tenant.getPlanVersion() == null ? 0L : tenant.getPlanVersion();
        return new TenantSnapshot(
                tenant.getTenantId(),
                tenant.getName(),
                tenant.getType(),
                effectiveTier,
                planVersion,
                tenant.getOwnerId(),
                tenant.getStatus(),
                tenant.getRateLimitRpm(),
                tenant.getRateLimitTpm(),
                tenant.getActivityRecordingEnabled(),
                tenant.getPlaygroundEnabled(),
                tenant.getAuditEnabled());
    }

    public static TenantMembershipSnapshot toMembershipSnapshot(UserTenantDO membership) {
        return new TenantMembershipSnapshot(
                membership.getUserId(),
                membership.getTenantId(),
                membership.getRole());
    }
}
