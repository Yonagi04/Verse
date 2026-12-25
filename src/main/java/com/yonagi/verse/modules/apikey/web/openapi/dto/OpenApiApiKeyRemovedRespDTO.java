package com.yonagi.verse.modules.apikey.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OpenAPI 吊销 LLM API Key 响应体。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiApiKeyRemovedRespDTO {

    /** 是否吊销成功。 */
    private Boolean removed;

    /** 所属租户标识（字符串化大整数）。 */
    private String tenantId;

    /** 被吊销的 API Key 标识（字符串化大整数）。 */
    private String apiKeyId;
}
