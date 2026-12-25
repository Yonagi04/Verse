package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OpenAPI 加入申请审批结果响应。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiTenantJoinDecisionRespDTO {

    /** 申请单业务 ID（字符串）。 */
    private String requestId;

    /** 审批后的申请状态：APPROVED / REJECTED。 */
    private String status;
}
