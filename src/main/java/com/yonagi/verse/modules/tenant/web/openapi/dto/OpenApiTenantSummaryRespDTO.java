package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.Data;

/**
 * OpenAPI 租户列表单条摘要（剔除前端活跃状态、收藏、置顶等 UI 耦合字段）。
 */
@Data
public class OpenApiTenantSummaryRespDTO {

    /** 租户业务 ID（字符串）。 */
    private String tenantId;

    /** 租户名称。 */
    private String name;

    /** 租户类型：PERSONAL / TEAM。 */
    private String type;

    /** 租户生效套餐等级：FREE / STANDARD / PREMIUM。 */
    private String planTier;

    /** 当前用户在目标租户内的角色。 */
    private String role;

    /** 加入租户时间（上海时区 ISO-8601 字符串）。 */
    private String joinedAt;
}
