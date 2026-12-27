package com.yonagi.verse.common.security;

/**
 * OpenAPI 端点的租户作用域与白名单裁决模式。
 *
 * <p>配合 {@link OpenApiAccess} 使用，确保绑定了租户白名单（{@code allowed_tenant_ids}）的受限密钥
 * 无法通过跨租户个人接口或租户列表旁路泄露其他租户信息。</p>
 */
public enum OpenApiTenantScopeMode {

    /**
     * 路径携带 {@code tenantId} 参数；若密钥配置了租户白名单，进入控制器前必须命中白名单，
     * 否则在不触达业务库的情况下直接返回 403。
     */
    PATH_TENANT,

    /**
     * 仅用于 {@code GET /openapi/v1/tenants}；放行进入控制器后由控制器按租户白名单做交集过滤。
     */
    FILTERED_TENANT_LIST,

    /**
     * 仅用于 {@code GET /openapi/v1/users/me}；允许任意有效密钥自检当前脱敏身份与本密钥元数据。
     */
    KEY_SELF,

    /**
     * 平台全局公开静态目录（如模型标签、支付定价目录），不含任何用户或租户私有数据。
     */
    GLOBAL_CATALOG,

    /**
     * 跨租户个人聚合或账号级写操作（如创建新租户、个人费用预警、个人活动日历、个人通知收件箱）；
     * 绑定了租户白名单的受限密钥一律禁止调用（403）。
     */
    ACCOUNT_UNSCOPED
}
