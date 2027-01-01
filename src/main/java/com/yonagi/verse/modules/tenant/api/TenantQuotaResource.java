package com.yonagi.verse.modules.tenant.api;

/**
 * 跨模块汇总的租户配额资源类型。
 */
public enum TenantQuotaResource {

    /** 活跃 API Key 总数（租户维度）。 */
    API_KEY,

    /** 接入 LLM 服务总数（租户维度）。 */
    LLM_SERVICE,

    /** PlayGround 预设总数（租户内当前成员维度）。 */
    PLAYGROUND_PRESET,

    /** 自定义命名路由组总数（租户维度，不含内置默认 auto）。 */
    ROUTE_GROUP
}
