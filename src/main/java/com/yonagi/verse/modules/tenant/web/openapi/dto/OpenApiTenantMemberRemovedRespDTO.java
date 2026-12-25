package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OpenAPI 移除租户成员结果响应。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiTenantMemberRemovedRespDTO {

    /** 是否已成功移除成员。 */
    private Boolean removed;

    /** 租户业务 ID（字符串）。 */
    private String tenantId;

    /** 被移除成员的用户 ID（字符串）。 */
    private String memberId;
}
