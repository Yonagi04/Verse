package com.yonagi.verse.modules.llm.infra.resilience;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisRateLimiterTest {

    @Test
    @SuppressWarnings("unchecked")
    void checkPassesDynamicRpmViaLuaArgvAndRejectsWhenExceeded() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), eq("60"), eq("120"))).thenReturn(1L);
        when(redis.execute(any(RedisScript.class), anyList(), eq("600"), eq("120"))).thenReturn(0L);
        RedisRateLimiter rateLimiter = new RedisRateLimiter(redis);

        rateLimiter.check(RateLimitContext.builder().tenantId(20L).tenantRpm(60).build());
        verify(redis).execute(any(RedisScript.class), anyList(), eq("60"), eq("120"));

        ClientException ex = assertThrows(ClientException.class,
                () -> rateLimiter.check(RateLimitContext.builder().tenantId(20L).tenantRpm(600).build()));
        assertEquals(LlmForwardErrorCodeEnum.RATE_LIMIT_EXCEEDED.code(), ex.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void tryAcquireModelChecksTpmBeforeConsumingRpmAndPeekUsesSingleMget() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        RedisRateLimiter rateLimiter = new RedisRateLimiter(redis);

        // TPM 已达上限时直接返回 false，严禁先执行 Lua 扣减 RPM
        when(valueOps.get(anyString())).thenReturn("1000");
        assertFalse(rateLimiter.tryAcquireModel(101L, 60, 1000));
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(), any());

        // TPM 未满且 Lua 返回 1 时获取成功
        when(valueOps.get(anyString())).thenReturn("200");
        when(redis.execute(any(RedisScript.class), anyList(), eq("60"), eq("120"))).thenReturn(1L);
        assertTrue(rateLimiter.tryAcquireModel(101L, 60, 1000));

        // 批量只读探测使用单次 multiGet 汇总 RPM/TPM
        when(valueOps.multiGet(anyList())).thenReturn(List.of("12", "5000", "3", "200"));
        Map<Long, RateLimiter.ModelRateUsage> peek = rateLimiter.peekModelUsage(List.of(101L, 102L));
        assertEquals(12L, peek.get(101L).currentRpm());
        assertEquals(5000L, peek.get(101L).currentTpm());
        assertEquals(3L, peek.get(102L).currentRpm());
        assertEquals(200L, peek.get(102L).currentTpm());
    }
}
