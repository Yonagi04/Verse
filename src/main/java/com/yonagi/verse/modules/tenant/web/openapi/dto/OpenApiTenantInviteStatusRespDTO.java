package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OpenAPI 邀请码启停结果响应。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiTenantInviteStatusRespDTO {

    /** 邀请码记录 ID（字符串）。 */
    private String inviteId;

    /** 操作后的启用状态。 */
    private Boolean active;
}
