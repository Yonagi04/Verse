package com.yonagi.verse.modules.tenant.web.openapi.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * OpenAPI 拒绝加入申请请求参数（请求体可省略）。
 */
@Data
public class OpenApiTenantJoinRejectReqDTO {

    /** 拒绝理由（可选，不超过 255 字符）。 */
    @Size(max = 255, message = "审批理由不能超过255个字符")
    private String reviewComment;
}
