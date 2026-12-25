package com.yonagi.verse.modules.apikey.web.openapi.dto;

import com.yonagi.verse.modules.apikey.api.CostLimitConfig;
import lombok.Data;

/**
 * OpenAPI LLM API Key 列表项（仅返回脱敏前缀与配置元数据，永不含完整明文或哈希）。
 */
@Data
public class OpenApiApiKeyItemRespDTO {

    /** API Key 唯一标识（字符串化大整数）。 */
    private String apiKeyId;

    /** Key 备注名称。 */
    private String name;

    /** Key 识别前缀（明文前缀，用于识别）。 */
    private String keyPrefix;

    /** 状态枚举：{@code ACTIVE}（有效）或 {@code EXPIRED}（已过期）。 */
    private String status;

    /** 最近使用时间（上海时区秒级 ISO-8601；未使用为空）。 */
    private String lastUsedAt;

    /** 过期时间（上海时区秒级 ISO-8601；永不过期为空）。 */
    private String expiresAt;

    /** Key 级每分钟请求数上限（RPM；为空表示不限）。 */
    private Integer rateLimitRpm;

    /** Key 级每分钟 Token 数上限（TPM；为空表示不限）。 */
    private Integer rateLimitTpm;

    /** 创建时间（上海时区秒级 ISO-8601）。 */
    private String createdAt;

    /** 正式生效的成本预算配置。 */
    private CostLimitConfig costLimit;
}
