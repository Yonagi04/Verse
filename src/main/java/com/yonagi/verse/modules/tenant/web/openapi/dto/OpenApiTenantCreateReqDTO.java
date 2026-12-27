package com.yonagi.verse.modules.tenant.web.openapi.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * OpenAPI 创建团队租户请求参数。
 */
@Data
public class OpenApiTenantCreateReqDTO {

    /** 租户名称（1~25 字符）。 */
    @NotBlank(message = "租户名称不能为空")
    @Size(max = 25, message = "租户名称不能超过25个字符")
    private String name;

    /** 租户简介（可选，不超过 200 字符）。 */
    @Size(max = 200, message = "租户描述不能超过200个字符")
    private String description;
}
