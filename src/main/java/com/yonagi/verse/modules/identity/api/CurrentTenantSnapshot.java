package com.yonagi.verse.modules.identity.api;

/**
 * 当前租户解析结果快照，隔离身份域会话签发与租户域内部实体。
 */
public record CurrentTenantSnapshot(
        /** 当前租户 ID，无效时为空。 */ Long tenantId,
        /** 租户名称。 */ String name,
        /** 租户类型（PERSONAL/TEAM）。 */ String type,
        /** 当前用户在该租户的角色。 */ String role) {

    public static CurrentTenantSnapshot empty() {
        return new CurrentTenantSnapshot(null, null, null, null);
    }

    public boolean isValid() {
        return tenantId != null;
    }
}
