package com.yonagi.verse.modules.openapi.service;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.OpenApiKeyAuthPort;
import com.yonagi.verse.modules.openapi.infra.config.OpenApiProperties;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * OpenAPI 单 Key 读/写分桶原子 Redis Lua 限流器（支持无 TTL 脏键自愈，Redis 故障时 Fail-Closed）。
 */
@Slf4j
@Service
public class OpenApiRateLimiter {

    private static final String METRIC_RATE_LIMIT = "verse.openapi.ratelimit.total";

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> RATE_LIMIT_SCRIPT = new DefaultRedisScript<>("""
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            local limit = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            if current >= limit then
                local ttl = redis.call('TTL', KEYS[1])
                if ttl < 0 then
                    redis.call('EXPIRE', KEYS[1], window)
                    ttl = window
                elseif ttl == 0 then
                    ttl = 1
                end
                return {0, current, ttl}
            end
            local nextVal = redis.call('INCR', KEYS[1])
            local ttl = redis.call('TTL', KEYS[1])
            if nextVal == 1 or ttl < 0 then
                redis.call('EXPIRE', KEYS[1], window)
                ttl = window
            elseif ttl == 0 then
                ttl = 1
            end
            return {1, nextVal, ttl}
            """, List.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final OpenApiProperties properties;
    private final MeterRegistry meterRegistry;

    @Autowired
    public OpenApiRateLimiter(StringRedisTemplate stringRedisTemplate,
                              OpenApiProperties properties,
                              MeterRegistry meterRegistry) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
    }

    /**
     * 尝试为指定 OpenAPI Key 获取一次读或写配额。
     *
     * @param openApiKeyId OpenAPI Key 业务 ID
     * @param writeMethod  是否为写请求
     * @return 放行判定及当前窗口配额快照
     * @throws ServerException 当 Redis 不可用或返回异常结果时抛出（触发 Fail-Closed 503）
     */
    public AcquireResult acquire(Long openApiKeyId, boolean writeMethod) {
        String bucket = writeMethod ? "write" : "read";
        int limit = writeMethod
                ? properties.getRateLimit().getWriteRpm()
                : properties.getRateLimit().getReadRpm();
        int windowSeconds = properties.getRateLimit().getWindowSeconds();
        String key = RedisKeyConstant.OPENAPI_RATE_LIMIT_KEY + bucket + ":" + openApiKeyId;

        List<?> raw;
        try {
            raw = stringRedisTemplate.execute(
                    RATE_LIMIT_SCRIPT,
                    List.of(key),
                    String.valueOf(limit),
                    String.valueOf(windowSeconds));
        } catch (DataAccessException ex) {
            recordMetric(bucket, "unavailable");
            log.warn("[openapi-ratelimit] Redis 执行限流脚本失败: keyId={}, bucket={}, type={}",
                    openApiKeyId, bucket, ex.getClass().getSimpleName());
            throw new ServerException(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE);
        }

        if (raw == null || raw.size() < 3) {
            recordMetric(bucket, "unavailable");
            throw new ServerException(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE);
        }

        long allowedFlag = toLong(raw.get(0));
        long count = toLong(raw.get(1));
        long ttl = Math.max(1L, toLong(raw.get(2)));
        boolean allowed = allowedFlag == 1L;
        int remaining = (int) Math.max(0L, limit - count);
        recordMetric(bucket, allowed ? "allowed" : "rejected");

        return new AcquireResult(allowed, new OpenApiKeyAuthPort.RateLimitInfo(limit, remaining, ttl));
    }

    private long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }

    private void recordMetric(String bucket, String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC_RATE_LIMIT, "bucket", bucket, "outcome", outcome).increment();
        }
    }

    /** 限流尝试结果。 */
    public record AcquireResult(
            /** 是否放行。 */ boolean allowed,
            /** 窗口配额快照。 */ OpenApiKeyAuthPort.RateLimitInfo rateLimit) {
    }
}
