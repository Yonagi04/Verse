package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.Data;

/**
 * OpenAPI 租户详情响应（统一 String ID 与 Boolean 开关语义）。
 */
@Data
public class OpenApiTenantDetailRespDTO {

    /** 租户业务 ID（字符串）。 */
    private String tenantId;

    /** 租户名称。 */
    private String name;

    /** 租户类型：PERSONAL / TEAM。 */
    private String type;

    /** 租户生效套餐等级：FREE / STANDARD / PREMIUM。 */
    private String planTier;

    /** 租户简介（可为 null）。 */
    private String description;

    /** 当前用户在目标租户内的角色。 */
    private String role;

    /** 当前有效成员总数。 */
    private Long memberCount;

    /** 是否已开启模型调用审计配置。 */
    private Boolean auditEnabled;
}
