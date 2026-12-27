package com.yonagi.verse.modules.openapi.service;

import com.yonagi.verse.common.cache.QueryCache;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.OpenApiKeyAuthPort;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyGenerator;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyStatusEnum;
import com.yonagi.verse.modules.openapi.infra.adapter.OpenApiKeyUserClosedAsyncCleaner;
import com.yonagi.verse.modules.openapi.infra.config.OpenApiProperties;
import com.yonagi.verse.modules.openapi.infra.entity.OpenApiKeyDO;
import com.yonagi.verse.modules.openapi.infra.mapper.OpenApiKeyMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskExecutor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OpenApiKeyAuthenticatorTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-25T04:00:00Z"); // 2026-12-25T12:00:00+08:00
    private static final LocalDateTime FIXED_NOW = LocalDateTime.ofInstant(FIXED_INSTANT, SHANGHAI);
    private static final String VALID_TOKEN = "vok_" + "a1b2c3d4".repeat(8);
    private static final String KEY_HASH = "hash_" + "9".repeat(59);

    private QueryCache queryCache;
    private AesUtil aesUtil;
    private OpenApiKeyGenerator keyGenerator;
    private OpenApiKeyMapper openApiKeyMapper;
    private UserDirectoryPort userDirectory;
    private OpenApiRateLimiter rateLimiter;
    private OpenApiKeyUsageRecorder usageRecorder;
    private OpenApiKeyAuthenticator authenticator;

    @BeforeEach
    void setUp() {
        queryCache = mock(QueryCache.class);
        aesUtil = mock(AesUtil.class);
        keyGenerator = new OpenApiKeyGenerator();
        openApiKeyMapper = mock(OpenApiKeyMapper.class);
        userDirectory = mock(UserDirectoryPort.class);
        rateLimiter = mock(OpenApiRateLimiter.class);
        usageRecorder = mock(OpenApiKeyUsageRecorder.class);

        authenticator = new OpenApiKeyAuthenticator(
                queryCache, aesUtil, keyGenerator, openApiKeyMapper, userDirectory, rateLimiter, usageRecorder);
        authenticator.setClock(Clock.fixed(FIXED_INSTANT, SHANGHAI));

        when(aesUtil.hashForLookup(VALID_TOKEN)).thenReturn(KEY_HASH);
        when(queryCache.check(any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(0)).get());
    }

    @Test
    void invalidTokenFormatRejectedBeforeLookup() {
        assertEquals(OpenApiKeyAuthPort.Outcome.INVALID,
                authenticator.authenticate(null, false, "1.2.3.4").outcome());
        assertEquals(OpenApiKeyAuthPort.Outcome.INVALID,
                authenticator.authenticate("sk_" + "a".repeat(64), false, "1.2.3.4").outcome());
        assertEquals(OpenApiKeyAuthPort.Outcome.INVALID,
                authenticator.authenticate("vok_UPPERCASE" + "a".repeat(55), false, "1.2.3.4").outcome());
        assertEquals(OpenApiKeyAuthPort.Outcome.INVALID,
                authenticator.authenticate("vok_short", false, "1.2.3.4").outcome());

        verifyNoInteractions(aesUtil, queryCache, openApiKeyMapper, userDirectory, rateLimiter, usageRecorder);
    }

    @Test
    void unknownKeyHashReturnsInvalid() {
        stubCacheRead(null);

        OpenApiKeyAuthPort.AuthResult result = authenticator.authenticate(VALID_TOKEN, false, "10.0.0.1");

        assertEquals(OpenApiKeyAuthPort.Outcome.INVALID, result.outcome());
        verify(openApiKeyMapper, never()).selectAuthState(anyLong(), anyString());
        verifyNoInteractions(userDirectory, rateLimiter, usageRecorder);
    }

    @Test
    void revokedKeyInLiveDbIsRejectedImmediatelyEvenWhenIdCached() {
        stubCacheRead(1001L);
        OpenApiKeyDO revoked = activeState(1001L, 42L, FIXED_NOW.plusDays(10));
        revoked.setStatus(OpenApiKeyStatusEnum.STORED_REVOKED);
        when(openApiKeyMapper.selectAuthState(1001L, KEY_HASH)).thenReturn(revoked);

        OpenApiKeyAuthPort.AuthResult result = authenticator.authenticate(VALID_TOKEN, false, "10.0.0.1");

        assertEquals(OpenApiKeyAuthPort.Outcome.INVALID, result.outcome());
        assertEquals(1001L, result.openApiKeyId());
        assertEquals(42L, result.userId());
        verifyNoInteractions(userDirectory, rateLimiter, usageRecorder);
    }

    @Test
    void expiredKeyAtExactBoundaryReturnsExpired() {
        stubCacheRead(1002L);
        OpenApiKeyDO expiredAtBoundary = activeState(1002L, 42L, FIXED_NOW);
        when(openApiKeyMapper.selectAuthState(1002L, KEY_HASH)).thenReturn(expiredAtBoundary);

        OpenApiKeyAuthPort.AuthResult result = authenticator.authenticate(VALID_TOKEN, true, "10.0.0.1");

        assertEquals(OpenApiKeyAuthPort.Outcome.EXPIRED, result.outcome());
        assertEquals(1002L, result.openApiKeyId());
        verifyNoInteractions(userDirectory, rateLimiter, usageRecorder);
    }

    @Test
    void inactiveUserReturnsUserInactive() {
        stubCacheRead(1003L);
        when(openApiKeyMapper.selectAuthState(1003L, KEY_HASH)).thenReturn(activeState(1003L, 42L, null));
        when(userDirectory.findActiveUser(42L)).thenReturn(Optional.empty());

        OpenApiKeyAuthPort.AuthResult result = authenticator.authenticate(VALID_TOKEN, false, "10.0.0.1");

        assertEquals(OpenApiKeyAuthPort.Outcome.USER_INACTIVE, result.outcome());
        verifyNoInteractions(rateLimiter, usageRecorder);
    }

    @Test
    void rateLimiterRejectReturnsRateLimitedWithoutRecordingUsage() {
        stubCacheRead(1004L);
        when(openApiKeyMapper.selectAuthState(1004L, KEY_HASH)).thenReturn(activeState(1004L, 42L, FIXED_NOW.plusDays(5)));
        when(userDirectory.findActiveUser(42L)).thenReturn(Optional.of(activeUser(42L, "alice")));
        OpenApiKeyAuthPort.RateLimitInfo rl = new OpenApiKeyAuthPort.RateLimitInfo(60, 0, 18L);
        when(rateLimiter.acquire(1004L, true)).thenReturn(new OpenApiRateLimiter.AcquireResult(false, rl));

        OpenApiKeyAuthPort.AuthResult result = authenticator.authenticate(VALID_TOKEN, true, "10.0.0.1");

        assertEquals(OpenApiKeyAuthPort.Outcome.RATE_LIMITED, result.outcome());
        assertEquals(rl, result.rateLimit());
        verifyNoInteractions(usageRecorder);
    }

    @Test
    void rateLimiterUnavailableFailsClosed() {
        stubCacheRead(1005L);
        when(openApiKeyMapper.selectAuthState(1005L, KEY_HASH)).thenReturn(activeState(1005L, 42L, null));
        when(userDirectory.findActiveUser(42L)).thenReturn(Optional.of(activeUser(42L, "alice")));
        when(rateLimiter.acquire(1005L, false))
                .thenThrow(new ServerException(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE));

        OpenApiKeyAuthPort.AuthResult result = authenticator.authenticate(VALID_TOKEN, false, "10.0.0.1");

        assertEquals(OpenApiKeyAuthPort.Outcome.UNAVAILABLE, result.outcome());
        verifyNoInteractions(usageRecorder);
    }

    @Test
    void validKeyReturnsSuccessAndRecordsUsage() {
        stubCacheRead(1006L);
        when(openApiKeyMapper.selectAuthState(1006L, KEY_HASH))
                .thenReturn(activeState(1006L, 42L, FIXED_NOW.plusSeconds(1)));
        when(userDirectory.findActiveUser(42L)).thenReturn(Optional.of(activeUser(42L, "alice")));
        OpenApiKeyAuthPort.RateLimitInfo rl = new OpenApiKeyAuthPort.RateLimitInfo(120, 119, 60L);
        when(rateLimiter.acquire(1006L, false)).thenReturn(new OpenApiRateLimiter.AcquireResult(true, rl));

        OpenApiKeyAuthPort.AuthResult result = authenticator.authenticate(VALID_TOKEN, false, "198.51.100.7");

        assertEquals(OpenApiKeyAuthPort.Outcome.SUCCESS, result.outcome());
        assertEquals(1006L, result.openApiKeyId());
        assertEquals(42L, result.userId());
        assertEquals("alice", result.username());
        assertEquals("vok_a1b2c3", result.keyPrefix());
        assertEquals(rl, result.rateLimit());
        verify(usageRecorder).record(1006L, FIXED_NOW, "198.51.100.7");
    }

    @Test
    void rateLimiterUsesSeparateReadAndWriteBucketsAndFailsClosedOnRedisError() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        OpenApiProperties props = new OpenApiProperties();
        props.getRateLimit().setReadRpm(120);
        props.getRateLimit().setWriteRpm(60);
        props.getRateLimit().setWindowSeconds(60);
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        OpenApiRateLimiter limiter = new OpenApiRateLimiter(redis, props, metrics);

        when(redis.execute(any(RedisScript.class), eq(List.of(RedisKeyConstant.OPENAPI_RATE_LIMIT_KEY + "read:501")),
                eq("120"), eq("60"))).thenReturn(List.of(1L, 1L, 60L));
        OpenApiRateLimiter.AcquireResult readAllowed = limiter.acquire(501L, false);
        assertTrue(readAllowed.allowed());
        assertEquals(120, readAllowed.rateLimit().limit());
        assertEquals(119, readAllowed.rateLimit().remaining());
        assertEquals(60L, readAllowed.rateLimit().resetSeconds());

        when(redis.execute(any(RedisScript.class), eq(List.of(RedisKeyConstant.OPENAPI_RATE_LIMIT_KEY + "write:501")),
                eq("60"), eq("60"))).thenReturn(List.of(0L, 60L, 0L));
        OpenApiRateLimiter.AcquireResult writeRejected = limiter.acquire(501L, true);
        assertFalse(writeRejected.allowed());
        assertEquals(60, writeRejected.rateLimit().limit());
        assertEquals(0, writeRejected.rateLimit().remaining());
        assertEquals(1L, writeRejected.rateLimit().resetSeconds());

        when(redis.execute(any(RedisScript.class), eq(List.of(RedisKeyConstant.OPENAPI_RATE_LIMIT_KEY + "write:502")),
                eq("60"), eq("60"))).thenThrow(new DataAccessResourceFailureException("redis down"));
        ServerException ex = assertThrows(ServerException.class, () -> limiter.acquire(502L, true));
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE.code(), ex.getErrorCode());

        when(redis.execute(any(RedisScript.class), eq(List.of(RedisKeyConstant.OPENAPI_RATE_LIMIT_KEY + "read:503")),
                eq("120"), eq("60"))).thenReturn(null);
        ServerException nullEx = assertThrows(ServerException.class, () -> limiter.acquire(503L, false));
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE.code(), nullEx.getErrorCode());

        // Short Lua response (< 3 elements) -> fail closed UNAVAILABLE
        when(redis.execute(any(RedisScript.class), eq(List.of(RedisKeyConstant.OPENAPI_RATE_LIMIT_KEY + "read:504")),
                eq("120"), eq("60"))).thenReturn(List.of(1L, 1L));
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE.code(),
                assertThrows(ServerException.class, () -> limiter.acquire(504L, false)).getErrorCode());

        // String-serialized Lua numbers parsed safely & null meterRegistry tolerated
        OpenApiRateLimiter noMetricLimiter = new OpenApiRateLimiter(redis, props, null);
        when(redis.execute(any(RedisScript.class), eq(List.of(RedisKeyConstant.OPENAPI_RATE_LIMIT_KEY + "read:505")),
                eq("120"), eq("60"))).thenReturn(List.of("1", "5", "45"));
        OpenApiRateLimiter.AcquireResult parsedStr = noMetricLimiter.acquire(505L, false);
        assertTrue(parsedStr.allowed());
        assertEquals(115, parsedStr.rateLimit().remaining());
        assertEquals(45L, parsedStr.rateLimit().resetSeconds());

        assertEquals(1.0, metrics.counter("verse.openapi.ratelimit.total", "bucket", "read", "outcome", "allowed").count());
        assertEquals(1.0, metrics.counter("verse.openapi.ratelimit.total", "bucket", "write", "outcome", "rejected").count());
        assertEquals(1.0, metrics.counter("verse.openapi.ratelimit.total", "bucket", "write", "outcome", "unavailable").count());
        assertEquals(2.0, metrics.counter("verse.openapi.ratelimit.total",
                "bucket", "read", "outcome", "unavailable").count());
    }

    @Test
    void missingAuthStateInDbReturnsInvalidWithNullMetadata() {
        stubCacheRead(1009L);
        when(openApiKeyMapper.selectAuthState(1009L, KEY_HASH)).thenReturn(null);

        OpenApiKeyAuthPort.AuthResult result = authenticator.authenticate(VALID_TOKEN, false, "10.0.0.1");

        assertEquals(OpenApiKeyAuthPort.Outcome.INVALID, result.outcome());
        assertEquals(1009L, result.openApiKeyId());
        assertNull(result.userId());
        assertNull(result.keyPrefix());
    }

    @Test
    void usageRecorderDebouncesWithinWindowAndDegradesSafelyOnFailure() {
        OpenApiKeyMapper mapper = mock(OpenApiKeyMapper.class);
        TaskExecutor syncExecutor = Runnable::run;
        OpenApiKeyUsageRecorder recorder = new OpenApiKeyUsageRecorder(mapper, syncExecutor);

        recorder.record(null, FIXED_NOW, "1.1.1.1");
        recorder.record(2001L, null, "1.1.1.1");
        verifyNoInteractions(mapper);

        recorder.record(2001L, FIXED_NOW, "1.1.1.1");
        recorder.record(2001L, FIXED_NOW.plusSeconds(5), "1.1.1.2");
        recorder.record(2002L, FIXED_NOW, "2.2.2.2");

        verify(mapper, times(1)).updateLastUsedIfLater(2001L, FIXED_NOW, "1.1.1.1");
        verify(mapper, times(1)).updateLastUsedIfLater(2002L, FIXED_NOW, "2.2.2.2");

        doThrow(new RuntimeException("db timeout")).when(mapper).updateLastUsedIfLater(2003L, FIXED_NOW, "3.3.3.3");
        recorder.record(2003L, FIXED_NOW, "3.3.3.3");

        TaskExecutor rejectingExecutor = task -> {
            throw new RuntimeException("queue full");
        };
        OpenApiKeyUsageRecorder rejectingRecorder = new OpenApiKeyUsageRecorder(mapper, rejectingExecutor);
        rejectingRecorder.record(2004L, FIXED_NOW, "4.4.4.4");
    }

    @Test
    void decodesScopedKeyPermissionsAndFailsClosedOnCorruptOrEmptyJson() {
        stubCacheRead(1002L);
        when(userDirectory.findActiveUser(42L)).thenReturn(Optional.of(activeUser(42L, "alice")));
        when(rateLimiter.acquire(1002L, false)).thenReturn(new OpenApiRateLimiter.AcquireResult(
                true, new OpenApiKeyAuthPort.RateLimitInfo(120, 119, 60)));

        // Legacy null -> legacyFullAccess=true
        OpenApiKeyDO legacy = activeState(1002L, 42L, FIXED_NOW.plusDays(10));
        when(openApiKeyMapper.selectAuthState(1002L, KEY_HASH)).thenReturn(legacy);
        OpenApiKeyAuthPort.AuthResult legacyResult = authenticator.authenticate(VALID_TOKEN, false, "10.0.0.1");
        assertEquals(OpenApiKeyAuthPort.Outcome.SUCCESS, legacyResult.outcome());
        assertTrue(legacyResult.legacyFullAccess());
        assertNull(legacyResult.scopes());
        assertNull(legacyResult.allowedTenantIds());

        // Scoped + allowlisted -> exact immutable sets
        OpenApiKeyDO scoped = activeState(1002L, 42L, FIXED_NOW.plusDays(10));
        scoped.setScopesJson("[\"tenant:read\",\"usage:read\"]");
        scoped.setAllowedTenantIdsJson("[2001,2002]");
        when(openApiKeyMapper.selectAuthState(1002L, KEY_HASH)).thenReturn(scoped);
        OpenApiKeyAuthPort.AuthResult scopedResult = authenticator.authenticate(VALID_TOKEN, false, "10.0.0.1");
        assertEquals(OpenApiKeyAuthPort.Outcome.SUCCESS, scopedResult.outcome());
        assertFalse(scopedResult.legacyFullAccess());
        assertEquals(java.util.Set.of("tenant:read", "usage:read"), scopedResult.scopes());
        assertEquals(java.util.Set.of(2001L, 2002L), scopedResult.allowedTenantIds());

        // Empty array [] or corrupt JSON or unknown scope -> Fail-Closed INVALID
        for (String[] badPair : new String[][]{
                {"[]", null},
                {"{\"not\":\"array\"}", null},
                {"[\"unknown:scope\"]", null},
                {null, "[2001]"},
                {"[\"tenant:read\"]", "[]"},
                {"[\"tenant:read\"]", "[0]"},
                {"[\"tenant:read\"]", "not-json"}
        }) {
            OpenApiKeyDO corrupt = activeState(1002L, 42L, FIXED_NOW.plusDays(10));
            corrupt.setScopesJson(badPair[0]);
            corrupt.setAllowedTenantIdsJson(badPair[1]);
            when(openApiKeyMapper.selectAuthState(1002L, KEY_HASH)).thenReturn(corrupt);
            OpenApiKeyAuthPort.AuthResult denied = authenticator.authenticate(VALID_TOKEN, false, "10.0.0.1");
            assertEquals(OpenApiKeyAuthPort.Outcome.INVALID, denied.outcome());
        }
    }

    @Test
    void closedUserCleanerRunsAtOrder15AndDelegates() {
        OpenApiKeyService service = mock(OpenApiKeyService.class);
        OpenApiKeyUserClosedAsyncCleaner cleaner = new OpenApiKeyUserClosedAsyncCleaner(service);

        assertEquals(15, cleaner.order());
        cleaner.cleanClosedUser(99L);
        verify(service).revokeClosedUserKeys(99L);
    }

    @SuppressWarnings("unchecked")
    private void stubCacheRead(Long keyId) {
        when(queryCache.read(eq("openapi-key-id"), eq(RedisKeyConstant.OPENAPI_KEY_AUTH_ID_KEY),
                eq(KEY_HASH), eq(Long.class), anyList(), anyLong(), any(Supplier.class)))
                .thenReturn(keyId);
    }

    private OpenApiKeyDO activeState(Long keyId, Long userId, LocalDateTime expiresAt) {
        OpenApiKeyDO row = new OpenApiKeyDO();
        row.setOpenApiKeyId(keyId);
        row.setUserId(userId);
        row.setKeyPrefix("vok_a1b2c3");
        row.setStatus(OpenApiKeyStatusEnum.STORED_ACTIVE);
        row.setExpiresAt(expiresAt);
        assertNull(row.getKeyHash());
        return row;
    }

    private UserDirectoryPort.UserProfileView activeUser(Long userId, String username) {
        return new UserDirectoryPort.UserProfileView(userId, username, username, null, 1, 0, null);
    }
}
