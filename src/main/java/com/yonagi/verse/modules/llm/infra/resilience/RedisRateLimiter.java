package com.yonagi.verse.modules.llm.infra.resilience;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 限流实现 — RPM 硬限流采用 1-RTT 原子 Redis Lua 分钟窗口脚本（动态上限由 {@code ARGV} 传入，
 * 升级与改库降级 0 延迟生效），TPM 软限流采用 Redis 分钟计数器，三级维度（租户 → Key → 模型）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RedisRateLimiter implements RateLimiter, TenantRateLimitInvalidator {

    private static final String DIM_TENANT = "tenant";
    private static final String DIM_KEY = "key";
    private static final String DIM_MODEL = "model";

    /** 分钟级计数窗口 TTL（秒）：2 分钟足够覆盖跨分钟边界且无历史键残留。 */
    private static final int WINDOW_TTL_SECONDS = 120;

    private static final DefaultRedisScript<Long> RPM_ACQUIRE_SCRIPT = new DefaultRedisScript<>("""
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            if current >= tonumber(ARGV[1]) then return 0 end
            local nextVal = redis.call('INCR', KEYS[1])
            if nextVal == 1 then
              redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate stringRedisTemplate;

    @Override
    public void check(RateLimitContext ctx) {
        checkDimension(DIM_TENANT, ctx.getTenantId(), ctx.getTenantRpm(), ctx.getTenantTpm());
        checkDimension(DIM_KEY, ctx.getApiKeyId(), ctx.getApiKeyRpm(), ctx.getApiKeyTpm());
        checkDimension(DIM_MODEL, ctx.getServiceId(), ctx.getModelRpm(), ctx.getModelTpm());
    }

    @Override
    public void checkTenantAndKey(RateLimitContext ctx) {
        checkDimension(DIM_TENANT, ctx.getTenantId(), ctx.getTenantRpm(), ctx.getTenantTpm());
        checkDimension(DIM_KEY, ctx.getApiKeyId(), ctx.getApiKeyRpm(), ctx.getApiKeyTpm());
    }

    @Override
    public boolean tryAcquireModel(Long serviceId, Integer modelRpm, Integer modelTpm) {
        if (serviceId == null) {
            return true;
        }
        // 先检查只读 TPM 水位，避免 TPM 已满载时浪费扣减该模型的 RPM 计数。
        if (modelTpm != null && modelTpm > 0 && currentTpm(DIM_MODEL, serviceId) >= modelTpm) {
            return false;
        }
        if (modelRpm != null && modelRpm > 0 && !tryAcquireRpm(DIM_MODEL, serviceId, modelRpm)) {
            return false;
        }
        return true;
    }

    @Override
    public Map<Long, ModelRateUsage> peekModelUsage(Collection<Long> serviceIds) {
        if (serviceIds == null || serviceIds.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = serviceIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        long minute = epochMinute();
        List<String> keys = new ArrayList<>(ids.size() * 2);
        for (Long id : ids) {
            keys.add(RedisKeyConstant.RATE_LIMIT_RPM_KEY + DIM_MODEL + ":" + id + ":" + minute);
            keys.add(RedisKeyConstant.RATE_LIMIT_TPM_KEY + DIM_MODEL + ":" + id + ":" + minute);
        }
        try {
            List<String> values = stringRedisTemplate.opsForValue().multiGet(keys);
            if (values == null || values.size() != keys.size()) {
                return Map.of();
            }
            Map<Long, ModelRateUsage> result = new HashMap<>(ids.size());
            for (int i = 0; i < ids.size(); i++) {
                long rpm = parseCounter(values.get(i * 2));
                long tpm = parseCounter(values.get(i * 2 + 1));
                result.put(ids.get(i), new ModelRateUsage(rpm, tpm));
            }
            return result;
        } catch (RuntimeException e) {
            log.debug("[llm-ratelimit] 批量探测模型限流水位失败，降级为空快照: count={}", ids.size(), e);
            return Map.of();
        }
    }

    @Override
    public void settle(RateLimitContext ctx, int totalTokens) {
        settleDimension(DIM_TENANT, ctx.getTenantId(), ctx.getTenantTpm(), totalTokens);
        settleDimension(DIM_KEY, ctx.getApiKeyId(), ctx.getApiKeyTpm(), totalTokens);
        settleDimension(DIM_MODEL, ctx.getServiceId(), ctx.getModelTpm(), totalTokens);
    }

    @Override
    public void invalidateTenantRpm(Long tenantId) {
        // RPM 上限已由 Lua 脚本每次请求动态通过 ARGV 传入，变更立即生效；无需删除历史窗口键。
    }

    /** 单维度检查：RPM 硬限流（请求前原子校验并扣减）+ TPM 软限流（读已结算计数），任一超限抛 A000802。 */
    private void checkDimension(String dimension, Long id, Integer rpm, Integer tpm) {
        if (id == null) {
            return;
        }
        if (rpm != null && rpm > 0 && !tryAcquireRpm(dimension, id, rpm)) {
            throw new ClientException(LlmForwardErrorCodeEnum.RATE_LIMIT_EXCEEDED);
        }
        if (tpm != null && tpm > 0 && currentTpm(dimension, id) >= tpm) {
            throw new ClientException(LlmForwardErrorCodeEnum.RATE_LIMIT_EXCEEDED);
        }
    }

    private boolean tryAcquireRpm(String dimension, Long id, int rpm) {
        String key = RedisKeyConstant.RATE_LIMIT_RPM_KEY + dimension + ":" + id + ":" + epochMinute();
        Long allowed = stringRedisTemplate.execute(RPM_ACQUIRE_SCRIPT, List.of(key),
                String.valueOf(rpm), String.valueOf(WINDOW_TTL_SECONDS));
        return Long.valueOf(1L).equals(allowed);
    }

    private long currentTpm(String dimension, Long id) {
        String key = RedisKeyConstant.RATE_LIMIT_TPM_KEY + dimension + ":" + id + ":" + epochMinute();
        String value = stringRedisTemplate.opsForValue().get(key);
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            log.warn("[llm-ratelimit] TPM 计数非数值: key={}, value={}", key, value);
            return 0L;
        }
    }

    private void settleDimension(String dimension, Long id, Integer tpm, int totalTokens) {
        if (id == null || tpm == null || tpm <= 0 || totalTokens <= 0) {
            return;
        }
        String key = RedisKeyConstant.RATE_LIMIT_TPM_KEY + dimension + ":" + id + ":" + epochMinute();
        stringRedisTemplate.opsForValue().increment(key, totalTokens);
        stringRedisTemplate.expire(key, WINDOW_TTL_SECONDS, TimeUnit.SECONDS);
    }

    private long parseCounter(String value) {
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private long epochMinute() {
        return System.currentTimeMillis() / 60_000L;
    }
}
