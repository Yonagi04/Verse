package com.yonagi.verse.common.security;

/**
 * 当前活动租户查询端口，隔离安全过滤器与租户域持久化实体。
 */
public interface TenantContextPort {

    /** 解析用户当前活动租户及角色快照。 */
    ActiveTenant resolveActiveTenant(Long userId);

    /** 当前活动租户与角色快照。 */
    record ActiveTenant(
            /** 当前活动租户 ID，可为空。 */ Long tenantId,
            /** 当前租户内角色名称，可为空。 */ String role) {
        public static final ActiveTenant EMPTY = new ActiveTenant(null, null);
    }
}
