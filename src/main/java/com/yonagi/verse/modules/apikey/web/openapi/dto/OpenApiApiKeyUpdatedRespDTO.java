package com.yonagi.verse.modules.apikey.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OpenAPI 更新 LLM API Key 响应体。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiApiKeyUpdatedRespDTO {

    /** 被更新的 API Key 唯一标识（字符串化大整数）。 */
    private String apiKeyId;

    /** 是否更新成功。 */
    private Boolean updated;
}
