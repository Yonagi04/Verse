package com.yonagi.verse.modules.openapi.web.dto;

import lombok.Data;
import lombok.ToString;

/**
 * 创建 OpenAPI 密钥成功响应（完整明文仅在本次返回一次）。
 */
@Data
@ToString(exclude = "secretKey")
public class OpenApiKeyCreateRespDTO {

    /** OpenAPI Key 业务唯一标识（字符串防止前端精度丢失）。 */
    private String openApiKeyId;

    /** 密钥名称。 */
    private String name;

    /** 完整明文密钥（vok_ 前缀，仅创建时展示一次）。 */
    private String secretKey;

    /** 脱敏展示掩码（如 vok_a1b2c3...9f0e）。 */
    private String maskedKey;

    /** 有效期策略编码。 */
    private String expiryPolicy;

    /** 当前状态：ACTIVE。 */
    private String status;

    /** 过期时间（上海时区 ISO-8601 字符串，长期有效为 null）。 */
    private String expiresAt;

    /** 创建时间（上海时区 ISO-8601 字符串）。 */
    private String createdAt;

    /** 一次性明文保存安全提示文案。 */
    private String securityNotice;
}
