package com.yonagi.verse.modules.openapi.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 重命名 OpenAPI 密钥请求参数。
 */
@Data
public class OpenApiKeyRenameReqDTO {

    /** 新密钥名称（1~64 字符）。 */
    @NotBlank(message = "密钥名称不能为空")
    @Size(max = 64, message = "密钥名称不能超过64个字符")
    private String name;
}
