package com.yonagi.verse.modules.apikey.web.openapi.dto;

import com.yonagi.verse.modules.apikey.api.CostLimitConfig;
import lombok.Data;
import lombok.ToString;

/**
 * OpenAPI 创建 LLM API Key 响应体（完整 {@code sk_} 明文仅在创建时一次性返回）。
 */
@Data
@ToString(exclude = "apiKey")
public class OpenApiApiKeyCreatedRespDTO {

    /** API Key 唯一标识（字符串化大整数）。 */
    private String apiKeyId;

    /** Key 备注名称。 */
    private String name;

    /** 完整 LLM API Key 明文（{@code sk_} 前缀，仅创建时展示一次）。 */
    private String apiKey;

    /** 过期时间（上海时区秒级 ISO-8601；为空表示永不过期）。 */
    private String expiresAt;

    /** 正式生效的成本预算配置。 */
    private CostLimitConfig costLimit;

    /** 一次性展示安全提醒文案。 */
    private String securityNotice;
}
