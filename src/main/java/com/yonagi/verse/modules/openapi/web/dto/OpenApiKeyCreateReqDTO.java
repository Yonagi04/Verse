package com.yonagi.verse.modules.openapi.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 创建 OpenAPI 密钥请求参数。
 */
@Data
public class OpenApiKeyCreateReqDTO {

    /** 密钥名称（用户自定义备注，1~64 字符）。 */
    @NotBlank(message = "密钥名称不能为空")
    @Size(max = 64, message = "密钥名称不能超过64个字符")
    private String name;

    /** 有效期策略：ONE_MONTH / THREE_MONTHS / SIX_MONTHS / ONE_YEAR / NEVER。 */
    @NotBlank(message = "请选择密钥有效期")
    private String expiryPolicy;
}
