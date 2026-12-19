package com.yonagi.verse.modules.llm.infra.resilience;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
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
}
