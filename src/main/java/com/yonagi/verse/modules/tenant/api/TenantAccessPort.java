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

    /** 在事务内对启用租户加排他锁（{@code FOR UPDATE}），作为控制面配额写入的第一把锁。 */
    TenantSnapshot lockActiveTenantForUpdate(Long tenantId);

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

    /** 校验团队租户启用且用户为有效管理员（ADMIN 或 SUPER_ADMIN），严格遵循存在->成员->团队->管理员顺序。 */
    default TenantSnapshot requireTeamAdmin(Long userId, Long tenantId) {
        return requireTeamAdmin(userId, tenantId, TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
    }

    /** 校验团队租户启用且用户为有效管理员，允许指定非团队租户时的错误码以兼容既有契约。 */
    TenantSnapshot requireTeamAdmin(Long userId, Long tenantId, TenantErrorCodeEnum notTeamError);

    /** 校验目标为启用中的团队租户。 */
    TenantSnapshot requireTeam(Long tenantId, TenantErrorCodeEnum errorCode);

    /** 租户对外只读快照。 */
    record TenantSnapshot(
            /** 租户 ID。 */ Long tenantId,
            /** 租户名称。 */ String name,
            /** 租户类型（PERSONAL / TEAM）。 */ String type,
            /** 生效套餐等级（PERSONAL 强制为 FREE）。 */ TenantPlanTier planTier,
            /** 套餐并发版本号。 */ Long planVersion,
            /** 所有者用户 ID。 */ Long ownerId,
            /** 租户状态。 */ Integer status,
            /** 租户 RPM 限流。 */ Integer rateLimitRpm,
            /** 租户 TPM 限流。 */ Integer rateLimitTpm,
            /** 是否开启租户动态记录（1=开启）。 */ Integer activityRecordingEnabled,
            /** 是否开启 Playground（1=开启）。 */ Integer playgroundEnabled,
            /** 是否开启 LLM 审计日志（1=开启）。 */ Integer auditEnabled) {

        /** 兼容旧构造签名（默认 FREE / 版本 0），供历史调用或测试使用。 */
        public TenantSnapshot(Long tenantId, String name, String type, Long ownerId, Integer status,
                              Integer rateLimitRpm, Integer rateLimitTpm, Integer activityRecordingEnabled,
                              Integer playgroundEnabled, Integer auditEnabled) {
            this(tenantId, name, type, TenantPlanPolicy.effectiveTier(type, TenantPlanTier.FREE), 0L,
                    ownerId, status, rateLimitRpm, rateLimitTpm, activityRecordingEnabled,
                    playgroundEnabled, auditEnabled);
        }

        /** 解析当前租户生效的不可变权益快照。 */
        public TenantPlanEntitlement entitlement() {
            return TenantPlanPolicy.resolve(type, planTier);
        }
    }

    /** 租户成员关系对外只读快照。 */
    record TenantMembershipSnapshot(
            /** 用户 ID。 */ Long userId,
            /** 租户 ID。 */ Long tenantId,
            /** 成员角色。 */ String role) {
    }
}
