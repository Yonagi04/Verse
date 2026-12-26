package com.yonagi.verse.common.security;

import java.util.Set;

/**
 * OpenAPI 密钥鉴权与限流安全端口（SPI）。
 *
 * <p>位于 {@code common.security}，隔离网关过滤器与 {@code modules.openapi} 的持久化、缓存、限流及遥测回写实现。</p>
 */
public interface OpenApiKeyAuthPort {

    /**
     * 校验 OpenAPI 密钥实时状态、权限范围、归属账号有效性、执行读/写分桶限流，并在通过后异步登记最近使用记录。
     *
     * @param rawToken    已通过前缀与格式预检的原始 Bearer Token
     * @param writeMethod 是否为写请求（非 GET/HEAD/OPTIONS）
     * @param clientIp    已清洗并截断的客户端来源 IP
     * @return 鉴权与限流判定结果，永不为 {@code null}
     */
    AuthResult authenticate(String rawToken, boolean writeMethod, String clientIp);

    /** OpenAPI 鉴权结果枚举。 */
    enum Outcome {
        /** 鉴权与限流均通过。 */
        SUCCESS,
        /** 密钥不存在、已吊销、权限配置损坏或格式无效。 */
        INVALID,
        /** 密钥已过有效期。 */
        EXPIRED,
        /** 密钥归属用户已被禁用或注销。 */
        USER_INACTIVE,
        /** 触发单 Key 分桶限流。 */
        RATE_LIMITED,
        /** 鉴权或限流基础设施暂不可用。 */
        UNAVAILABLE
    }

    /** 限流窗口配额快照，用于输出 {@code X-RateLimit-*} 与 {@code Retry-After} 响应头。 */
    record RateLimitInfo(
            /** 当前窗口请求上限。 */ int limit,
            /** 当前窗口剩余次数。 */ int remaining,
            /** 当前窗口重置剩余秒数（至少为 1）。 */ long resetSeconds) {
    }

    /** OpenAPI 鉴权与限流综合结果。 */
    record AuthResult(
            /** 鉴权结果。 */ Outcome outcome,
            /** OpenAPI Key 业务 ID（定位成功后非空）。 */ Long openApiKeyId,
            /** 归属用户 ID（成功时非空）。 */ Long userId,
            /** 归属用户名（成功时非空）。 */ String username,
            /** 脱敏展示前缀（用于脱敏日志）。 */ String keyPrefix,
            /** 限流配额信息（执行限流后非空）。 */ RateLimitInfo rateLimit,
            /** 是否为存量全权密钥（仅 {@code scopes_json IS NULL} 为 true）。 */ boolean legacyFullAccess,
            /** 密钥授予的不可变 Scope 集合（存量全权或失败时为 null）。 */ Set<String> scopes,
            /** 密钥限定的不可变租户白名单（不限租户或失败时为 null）。 */ Set<Long> allowedTenantIds) {

        /** 兼容旧 5 参工厂方法（默认历史全权、不限租户）。 */
        public static AuthResult success(Long openApiKeyId, Long userId, String username,
                                         String keyPrefix, RateLimitInfo rateLimit) {
            return success(openApiKeyId, userId, username, keyPrefix, rateLimit, true, null, null);
        }

        /** 构造携带细粒度 Scope 与租户白名单的鉴权通过结果。 */
        public static AuthResult success(Long openApiKeyId, Long userId, String username,
                                         String keyPrefix, RateLimitInfo rateLimit,
                                         boolean legacyFullAccess, Set<String> scopes, Set<Long> allowedTenantIds) {
            Set<String> immutableScopes = scopes == null ? null : Set.copyOf(scopes);
            Set<Long> immutableTenants = allowedTenantIds == null ? null : Set.copyOf(allowedTenantIds);
            return new AuthResult(Outcome.SUCCESS, openApiKeyId, userId, username, keyPrefix, rateLimit,
                    legacyFullAccess, immutableScopes, immutableTenants);
        }

        /** 构造限流拒绝结果。 */
        public static AuthResult rateLimited(Long openApiKeyId, Long userId, String keyPrefix,
                                             RateLimitInfo rateLimit) {
            return new AuthResult(Outcome.RATE_LIMITED, openApiKeyId, userId, null, keyPrefix, rateLimit,
                    false, null, null);
        }

        /** 构造无主体拒绝结果。 */
        public static AuthResult failure(Outcome outcome) {
            return new AuthResult(outcome, null, null, null, null, null, false, null, null);
        }

        /** 构造已定位 Key 的拒绝结果（便于审计日志定位 Key）。 */
        public static AuthResult failure(Outcome outcome, Long openApiKeyId, Long userId, String keyPrefix) {
            return new AuthResult(outcome, openApiKeyId, userId, null, keyPrefix, null, false, null, null);
        }
    }
}
