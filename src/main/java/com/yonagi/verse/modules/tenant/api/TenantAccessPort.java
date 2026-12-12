package com.yonagi.verse.modules.tenant.api;

import com.yonagi.verse.common.security.UserContext;

/**
 * 租户读取资格与权限校验公开端口，隔离外部业务域对 {@code TenantDO} 及租户内部策略类的直接依赖。
 */
public interface TenantAccessPort {

    /** 校验并返回启用中的租户快照。 */
    TenantSnapshot requireActiveTenant(Long tenantId);

    /** 在事务内对启用租户加共享锁（{@code FOR SHARE}），用于权限当前读。 */
    TenantSnapshot lockActiveTenantForShare(Long tenantId);

    /** 校验并返回用户的有效成员关系快照。 */
    TenantMembershipSnapshot requireMembership(Long userId, Long tenantId);

    /** 校验用户具备租户管理员权限（ADMIN 或 SUPER_ADMIN）。 */
    void requireAdmin(Long userId, Long tenantId);

    /** 校验租户启用且用户为有效成员，返回租户快照。 */
    TenantSnapshot requireMember(Long userId, Long tenantId);

    /** 校验当前上下文与目标租户有效成员及角色一致。 */
    TenantSnapshot requireContext(UserContext actor, Long tenantId);

    /** 校验团队租户启用且用户为有效成员。 */
    TenantSnapshot requireTeamMember(Long userId, Long tenantId);

    /** 校验目标为启用中的团队租户。 */
    TenantSnapshot requireTeam(Long tenantId, TenantErrorCodeEnum errorCode);

    /** 租户对外只读快照。 */
    record TenantSnapshot(
            /** 租户 ID。 */ Long tenantId,
            /** 租户名称。 */ String name,
            /** 租户类型（PERSONAL / TEAM）。 */ String type,
            /** 所有者用户 ID。 */ Long ownerId,
            /** 租户状态。 */ Integer status,
            /** 租户 RPM 限流。 */ Integer rateLimitRpm,
            /** 租户 TPM 限流。 */ Integer rateLimitTpm,
            /** 是否开启租户动态记录（1=开启）。 */ Integer activityRecordingEnabled,
            /** 是否开启 Playground（1=开启）。 */ Integer playgroundEnabled,
            /** 是否开启 LLM 审计日志（1=开启）。 */ Integer auditEnabled) {
    }

    /** 租户成员关系对外只读快照。 */
    record TenantMembershipSnapshot(
            /** 用户 ID。 */ Long userId,
            /** 租户 ID。 */ Long tenantId,
            /** 成员角色。 */ String role) {
    }
}
