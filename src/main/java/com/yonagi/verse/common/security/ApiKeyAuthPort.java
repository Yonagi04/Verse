package com.yonagi.verse.common.security;

/**
 * API Key 鉴权端口，隔离网关过滤器与 API Key 持久化/缓存/使用记录实现。
 */
public interface ApiKeyAuthPort {

    /**
     * 校验 API Key 并在通过后异步登记最近使用时间；无效或过期返回 {@code null}。
     *
     * @param rawToken 原始 Bearer Token
     * @return 合法 API Key 上下文，无效时为 {@code null}
     */
    AuthenticatedApiKey authenticateAndRecordUsage(String rawToken);

    /** 已通过实时核验的 API Key 身份与限流参数。 */
    record AuthenticatedApiKey(
            /** API Key ID。 */ Long apiKeyId,
            /** 归属用户 ID。 */ Long userId,
            /** 归属租户 ID。 */ Long tenantId,
            /** Key 级 RPM 限流。 */ Integer rateLimitRpm,
            /** Key 级 TPM 限流。 */ Integer rateLimitTpm) {
    }
}
