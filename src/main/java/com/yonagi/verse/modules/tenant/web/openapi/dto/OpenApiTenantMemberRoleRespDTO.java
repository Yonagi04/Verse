package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OpenAPI 成员角色变更结果响应。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiTenantMemberRoleRespDTO {

    /** 租户业务 ID（字符串）。 */
    private String tenantId;

    /** 成员用户 ID（字符串）。 */
    private String memberId;

    /** 变更后的最新角色。 */
    private String role;
}
