package com.yonagi.verse.modules.openapi.web.dto;

import lombok.Data;

/**
 * OpenAPI 密钥列表单条脱敏元数据（永不含明文或哈希）。
 */
@Data
public class OpenApiKeyItemRespDTO {

    /** OpenAPI Key 业务唯一标识（字符串）。 */
    private String openApiKeyId;

    /** 密钥名称。 */
    private String name;

    /** 脱敏展示掩码（如 vok_a1b2c3...9f0e）。 */
    private String maskedKey;

    /** 有效期策略编码。 */
    private String expiryPolicy;

    /** 实时派生状态：ACTIVE / EXPIRED / REVOKED。 */
    private String status;

    /** 过期时间（上海时区 ISO-8601 字符串，长期有效为 null）。 */
    private String expiresAt;

    /** 最近使用时间（上海时区 ISO-8601 字符串，尚未使用为 null）。 */
    private String lastUsedAt;

    /** 最近使用来源 IP（已脱敏清洗，尚未使用为 null）。 */
    private String lastUsedIp;

    /** 吊销时间（上海时区 ISO-8601 字符串，未吊销为 null）。 */
    private String revokedAt;

    /** 创建时间（上海时区 ISO-8601 字符串）。 */
    private String createdAt;
}
