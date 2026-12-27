package com.yonagi.verse.modules.openapi.service;

import com.yonagi.verse.common.cache.QueryCache;
import com.yonagi.verse.common.cache.QueryCacheDependencies;
import com.yonagi.verse.common.cache.QueryCacheTtl;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.OpenApiKeyAuthPort;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyGenerator;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyScopeCodec;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyStatusEnum;
import com.yonagi.verse.modules.openapi.infra.entity.OpenApiKeyDO;
import com.yonagi.verse.modules.openapi.infra.mapper.OpenApiKeyMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * OpenAPI 密钥实时鉴权、权限解析、账号复核、分桶限流与遥测登记实现。
 *
 * <p>Redis 仅缓存不可变映射 {@code key_hash -> open_api_key_id}；密钥吊销状态、到期时间、
 * 权限 Scope、租户白名单及归属用户账号有效性每次实时回源核验，保障吊销、过期与封禁/注销 0 延迟生效。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@QueryCacheDependencies({"t_openapi_key"})
public class OpenApiKeyAuthenticator implements OpenApiKeyAuthPort {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final QueryCache queryCache;
    private final AesUtil aesUtil;
    private final OpenApiKeyGenerator keyGenerator;
    private final OpenApiKeyMapper openApiKeyMapper;
    private final UserDirectoryPort userDirectory;
    private final OpenApiRateLimiter rateLimiter;
    private final OpenApiKeyUsageRecorder usageRecorder;
    private Clock clock = Clock.system(SHANGHAI);

    /** 供单测注入固定时钟，不影响生产装配。 */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    @Override
    public AuthResult authenticate(String rawToken, boolean writeMethod, String clientIp) {
        if (!keyGenerator.isValidFormat(rawToken)) {
            return AuthResult.failure(Outcome.INVALID);
        }

        String keyHash = aesUtil.hashForLookup(rawToken);
        Long openApiKeyId = queryCache.read(
                "openapi-key-id",
                RedisKeyConstant.OPENAPI_KEY_AUTH_ID_KEY,
                keyHash,
                Long.class,
                List.of("t_openapi_key"),
                TimeUnit.SECONDS.toMillis(QueryCacheTtl.HOURS_4),
                () -> openApiKeyMapper.selectKeyIdByHash(keyHash));
        if (openApiKeyId == null) {
            return AuthResult.failure(Outcome.INVALID);
        }

        OpenApiKeyDO state = queryCache.check(() -> openApiKeyMapper.selectAuthState(openApiKeyId, keyHash));
        if (state == null || !Integer.valueOf(OpenApiKeyStatusEnum.STORED_ACTIVE).equals(state.getStatus())) {
            return AuthResult.failure(Outcome.INVALID, openApiKeyId,
                    state == null ? null : state.getUserId(),
                    state == null ? null : state.getKeyPrefix());
        }

        LocalDateTime now = LocalDateTime.now(clock);
        if (state.getExpiresAt() != null && !state.getExpiresAt().isAfter(now)) {
            return AuthResult.failure(Outcome.EXPIRED, openApiKeyId, state.getUserId(), state.getKeyPrefix());
        }

        Optional<OpenApiKeyScopeCodec.DecodedAuthPermissions> permissions =
                OpenApiKeyScopeCodec.decodeForAuth(state.getScopesJson(), state.getAllowedTenantIdsJson());
        if (permissions.isEmpty()) {
            log.error("[openapi-auth] 密钥权限 JSON 损坏或非法（Fail-Closed 拒绝）: keyId={}, keyPrefix={}",
                    openApiKeyId, state.getKeyPrefix());
            return AuthResult.failure(Outcome.INVALID, openApiKeyId, state.getUserId(), state.getKeyPrefix());
        }

        Optional<UserDirectoryPort.UserProfileView> activeUser = userDirectory.findActiveUser(state.getUserId());
        if (activeUser.isEmpty()) {
            return AuthResult.failure(Outcome.USER_INACTIVE, openApiKeyId, state.getUserId(), state.getKeyPrefix());
        }

        OpenApiRateLimiter.AcquireResult rateLimit;
        try {
            rateLimit = rateLimiter.acquire(openApiKeyId, writeMethod);
        } catch (ServerException ex) {
            return AuthResult.failure(Outcome.UNAVAILABLE, openApiKeyId, state.getUserId(), state.getKeyPrefix());
        }
        if (!rateLimit.allowed()) {
            return AuthResult.rateLimited(openApiKeyId, state.getUserId(), state.getKeyPrefix(), rateLimit.rateLimit());
        }

        usageRecorder.record(openApiKeyId, now, clientIp);
        UserDirectoryPort.UserProfileView user = activeUser.get();
        OpenApiKeyScopeCodec.DecodedAuthPermissions decoded = permissions.get();
        return AuthResult.success(
                openApiKeyId,
                user.userId(),
                user.username(),
                state.getKeyPrefix(),
                rateLimit.rateLimit(),
                decoded.legacyFullAccess(),
                decoded.scopes(),
                decoded.allowedTenantIds());
    }
}
