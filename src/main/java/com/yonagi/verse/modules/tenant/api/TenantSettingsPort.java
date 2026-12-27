package com.yonagi.verse.modules.tenant.api;

/**
 * 租户基础设置读写与行锁协同端口，供预算域在整份设置保存事务内与成本限额保持一致的锁序和版本推进。
 */
public interface TenantSettingsPort {

    /**
     * 在写事务内按固定锁序锁定活跃租户、活跃用户与成员关系，并按需校验管理员权限。
     *
     * @param userId       操作用户 ID
     * @param tenantId     租户 ID
     * @param requireAdmin 是否要求管理员权限
     * @return 持锁后的租户设置状态与成员角色快照
     */
    LockedTenantSettings lockTenantForSettings(Long userId, Long tenantId, boolean requireAdmin);

    /**
     * 供 OpenAPI 租户预算读写使用的持锁权限校验入口：
     * 严格遵循 {@code 租户不存在/非成员 -> 404、账号注销 -> 401、非管理员 -> 403} 防枚举语义并携带租户名称。
     *
     * @param userId       操作用户 ID
     * @param tenantId     租户 ID
     * @param requireAdmin 是否要求管理员权限
     * @return 含租户名称的持锁快照
     */
    default LockedTenantSettingsOpenApi lockTenantForSettingsOpenApi(Long userId, Long tenantId, boolean requireAdmin) {
        LockedTenantSettings legacy = lockTenantForSettings(userId, tenantId, requireAdmin);
        return new LockedTenantSettingsOpenApi(
                legacy.tenantId(), null, legacy.type(), legacy.planTier(),
                legacy.settingsVersion(), legacy.playgroundEnabled(), legacy.memberRole());
    }

    /** 读取当前租户基础设置视图。 */
    TenantSettingsRespDTO getSettings(Long userId, Long tenantId);

    /** 在当前事务内更新租户基础设置并返回最新视图。 */
    TenantSettingsRespDTO updateSettings(Long userId, Long tenantId, TenantSettingsUpdateReqDTO request);

    /** 仅当成本预算变化而基础设置字段未变化时，按期望版本原子递增一次租户设置版本号。 */
    void bumpSettingsVersion(Long tenantId, long expectedVersion, long nextVersion);

    /** 持锁后的租户设置状态与调用者角色快照。 */
    record LockedTenantSettings(
            /** 租户 ID。 */ Long tenantId,
            /** 租户类型（PERSONAL / TEAM）。 */ String type,
            /** 当前生效套餐等级。 */ TenantPlanTier planTier,
            /** 当前设置版本号。 */ long settingsVersion,
            /** 是否启用演练场（1=启用）。 */ Integer playgroundEnabled,
            /** 调用者在租户内的有效角色。 */ String memberRole) {

        /** 解析当前租户生效权益。 */
        public TenantPlanEntitlement entitlement() {
            return TenantPlanPolicy.resolve(type, planTier);
        }
    }

    /** 供 OpenAPI 租户成本预算使用的持锁租户设置状态与租户名称快照。 */
    record LockedTenantSettingsOpenApi(
            /** 租户 ID。 */ Long tenantId,
            /** 租户名称（用于动态记录）。 */ String tenantName,
            /** 租户类型（PERSONAL / TEAM）。 */ String type,
            /** 当前生效套餐等级。 */ TenantPlanTier planTier,
            /** 当前设置版本号。 */ long settingsVersion,
            /** 是否启用演练场（1=启用）。 */ Integer playgroundEnabled,
            /** 调用者在租户内的有效角色。 */ String memberRole) {

        /** 解析当前租户生效权益。 */
        public TenantPlanEntitlement entitlement() {
            return TenantPlanPolicy.resolve(type, planTier);
        }
    }
}
