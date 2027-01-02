package com.yonagi.verse.modules.llm.infra.routing;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.llm.domain.routing.SessionIdentity;
import com.yonagi.verse.modules.llm.domain.routing.StickyAnchorState;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 智能路由会话粘性与 Responses API 响应链强绑定 Redis 存储封装。
 *
 * <p>职责边界与核心不变量：</p>
 * <ul>
 *     <li>v2 软粘性使用独立键前缀 {@link RedisKeyConstant#LLM_ROUTING_STICKY_V2_KEY}（Redis Hash）与单 Key 原子 Lua CAS/墓碑脚本，
 *     与 v1 静态模式 {@link RedisKeyConstant#LLM_ROUTING_STICKY_KEY}（Redis String）物理隔离，零 {@code WRONGTYPE} 冲突；</li>
 *     <li>软粘性严格遵循弱依赖隔离（Redis 异常静默降级并打点 {@code redis.degraded}，绝不阻断主转发）；</li>
 *     <li>Responses {@code previous_response_id} 强绑定查找严格 Fail-Closed（Redis 不可用抛出 {@link ResponsesBindingStoreException}，绝不跨模型转发）；</li>
 *     <li>全部 Redis Key 均按 {@code tenantId + apiKeyId} 强制隔离，日志严禁打印原始会话键值与响应 ID。</li>
 * </ul>
 */
@Slf4j
@Component
public class SessionStickinessStore {

    private static final long MIN_TOMBSTONE_TTL_SECONDS = 300L;
    private static final long MAX_TOMBSTONE_TTL_SECONDS = 600L;

    /**
     * v2 软粘性锚点单 Key 原子 CAS 提交脚本（防并发晚返回覆写旧模型及墓碑过期后慢旧模型复活）。
     *
     * <p>返回值：0 = stale_rejected，1 = created，2 = refreshed，3 = migrated。</p>
     */
    private static final DefaultRedisScript<Long> COMMIT_ANCHOR_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local expectedGen = tonumber(ARGV[1]) or 0
            -- 64 位雪花 serviceId 超出 Lua 5.1 IEEE-754 双精度 53 位精确整数范围，必须全程按原始十进制字符串比对与存储。
            local expectedSidRaw = ARGV[2] or '0'
            local actualSidRaw = ARGV[3] or ''
            local tierLevel = tonumber(ARGV[4]) or 1
            local isSlow = tonumber(ARGV[5]) or 0
            local ttlSec = tonumber(ARGV[6]) or 1800
            local nowMsRaw = ARGV[7] or '0'

            if actualSidRaw == '' or actualSidRaw == '0' then
              return 0
            end

            local cur = redis.call('HMGET', key, 'sid', 'gen', 'slow')
            local curSidRaw = cur[1]
            local curGenRaw = cur[2]
            local curSlowRaw = cur[3]

            if (not curSidRaw) and (not curGenRaw) then
              if expectedGen > 0 and actualSidRaw == expectedSidRaw and isSlow == 1 then
                return 0
              end
              local nextGen = expectedGen + 1
              redis.call('HSET', key,
                'sid', actualSidRaw,
                'tier', tostring(tierLevel),
                'gen', tostring(nextGen),
                'slow', tostring(isSlow),
                'updatedAt', nowMsRaw)
              redis.call('EXPIRE', key, ttlSec)
              return 1
            end

            local curGen = tonumber(curGenRaw) or 0
            local curSlow = tonumber(curSlowRaw) or 0

            if curSidRaw == actualSidRaw then
              local sameGen = (curGen == expectedGen)
              local coldStartPeer = (expectedGen == 0 and curGen == 1)
              local concurrentSameMigration = (expectedGen > 0 and expectedSidRaw ~= actualSidRaw and curGen == expectedGen + 1)
              if not (sameGen or coldStartPeer or concurrentSameMigration) then
                return 0
              end
              local nextSlow = 0
              if isSlow == 1 then
                nextSlow = curSlow + 1
              end
              redis.call('HSET', key,
                'sid', actualSidRaw,
                'tier', tostring(tierLevel),
                'gen', tostring(curGen),
                'slow', tostring(nextSlow),
                'updatedAt', nowMsRaw)
              redis.call('EXPIRE', key, ttlSec)
              return 2
            end

            if curGen == expectedGen then
              local nextGen = curGen + 1
              redis.call('HSET', key,
                'sid', actualSidRaw,
                'tier', tostring(tierLevel),
                'gen', tostring(nextGen),
                'slow', tostring(isSlow),
                'updatedAt', nowMsRaw)
              redis.call('EXPIRE', key, ttlSec)
              return 3
            end

            return 0
            """, Long.class);

    /**
     * v2 软粘性锚点单 Key 原子墓碑失效脚本（推进代际并置 {@code sid=0}，防止在途旧请求晚返回复活故障锚点）。
     *
     * <p>返回值：1 = invalidated，0 = invalidate_skipped。</p>
     */
    private static final DefaultRedisScript<Long> INVALIDATE_ANCHOR_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local expectedGen = tonumber(ARGV[1]) or 0
            local failedSidRaw = ARGV[2] or ''
            local tombstoneTtlSec = tonumber(ARGV[3]) or 300
            local nowMsRaw = ARGV[4] or '0'

            if expectedGen <= 0 or failedSidRaw == '' or failedSidRaw == '0' then
              return 0
            end

            local cur = redis.call('HMGET', key, 'sid', 'gen')
            local curSidRaw = cur[1]
            local curGen = tonumber(cur[2]) or 0

            if curGen > 0 and curGen == expectedGen and curSidRaw == failedSidRaw then
              redis.call('HSET', key,
                'sid', '0',
                'tier', '0',
                'gen', tostring(curGen + 1),
                'slow', '0',
                'updatedAt', nowMsRaw)
              redis.call('EXPIRE', key, tombstoneTtlSec)
              return 1
            end

            return 0
            """, Long.class);

    private final StringRedisTemplate stringRedisTemplate;
    private volatile MeterRegistry meterRegistry;

    @Autowired
    public SessionStickinessStore(@Autowired(required = false) StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /** 当前是否已装配 Redis 模板（用于在纯本地无 Redis 环境下区分跳过与真实故障）。 */
    public boolean isAvailable() {
        return stringRedisTemplate != null;
    }

    /** 读取 STATIC 回退模式的 v1 String 粘性锚点；Redis 异常静默降级返回空。 */
    public Optional<StaticAnchor> readStaticAnchor(Long tenantId, Long apiKeyId,
                                                   String groupSegment, String sessionId) {
        if (stringRedisTemplate == null || tenantId == null || apiKeyId == null
                || groupSegment == null || sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        try {
            String raw = stringRedisTemplate.opsForValue().get(staticKey(tenantId, apiKeyId, groupSegment, sessionId));
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            int sep = raw.indexOf(':');
            long serviceId = Long.parseLong(sep > 0 ? raw.substring(0, sep) : raw);
            int tierLevel = sep > 0 ? Integer.parseInt(raw.substring(sep + 1)) : 0;
            return serviceId > 0L ? Optional.of(new StaticAnchor(serviceId, tierLevel)) : Optional.empty();
        } catch (RuntimeException e) {
            recordRedisDegraded("stickiness");
            return Optional.empty();
        }
    }

    /** 写入 STATIC 回退模式的 v1 String 粘性锚点；Redis 异常静默降级不影响主响应。 */
    public void writeStaticAnchor(Long tenantId, Long apiKeyId, String groupSegment,
                                  String sessionId, Long serviceId, int tierLevel, int ttlSeconds) {
        if (stringRedisTemplate == null || tenantId == null || apiKeyId == null
                || groupSegment == null || sessionId == null || sessionId.isBlank() || serviceId == null) {
            return;
        }
        try {
            String key = staticKey(tenantId, apiKeyId, groupSegment, sessionId);
            String value = serviceId + ":" + tierLevel;
            stringRedisTemplate.opsForValue().set(key, value, Math.max(60L, ttlSeconds), TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            recordRedisDegraded("stickiness");
            log.debug("[llm-routing] 写入 STATIC 会话粘性失败（不影响主响应）: tenantId={}", tenantId, e);
        }
    }

    /** 读取 DYNAMIC 模式 v2 Redis Hash 软粘性锚点；键不存在或 Redis 异常均安全返回 {@link StickyAnchorState#EMPTY}。 */
    public StickyAnchorState readDynamicAnchor(Long tenantId, Long apiKeyId,
                                               String groupSegment, SessionIdentity identity) {
        if (stringRedisTemplate == null || tenantId == null || apiKeyId == null
                || groupSegment == null || identity == null || !identity.isSoftStickiness()) {
            return StickyAnchorState.EMPTY;
        }
        try {
            String key = dynamicKey(tenantId, apiKeyId, groupSegment, identity);
            Map<Object, Object> raw = stringRedisTemplate.opsForHash().entries(key);
            if (raw == null || raw.isEmpty()) {
                return StickyAnchorState.EMPTY;
            }
            long sid = parseLong(raw.get("sid"), 0L);
            int tier = (int) parseLong(raw.get("tier"), 0L);
            long gen = parseLong(raw.get("gen"), 0L);
            int slow = (int) parseLong(raw.get("slow"), 0L);
            long updatedAt = parseLong(raw.get("updatedAt"), 0L);
            return new StickyAnchorState(sid > 0L ? sid : null, tier, gen, slow, updatedAt);
        } catch (RuntimeException e) {
            recordRedisDegraded("stickiness");
            log.debug("[llm-routing] 读取 v2 动态粘性锚点失败（静默降级无粘性）: tenantId={}, source={}",
                    tenantId, identity.metricSourceTag(), e);
            return StickyAnchorState.EMPTY;
        }
    }

    /** 执行 v2 软粘性锚点单 Key 原子 Lua CAS 提交。 */
    public AnchorWriteOutcome commitDynamicAnchor(Long tenantId, Long apiKeyId, String groupSegment,
                                                  SessionIdentity identity,
                                                  long expectedGen, long expectedSid,
                                                  long actualSid, int tierLevel,
                                                  boolean slow, int ttlSeconds) {
        if (stringRedisTemplate == null || tenantId == null || apiKeyId == null
                || groupSegment == null || identity == null || !identity.isSoftStickiness() || actualSid <= 0L) {
            return AnchorWriteOutcome.DEGRADED;
        }
        try {
            String key = dynamicKey(tenantId, apiKeyId, groupSegment, identity);
            long safeTtl = Math.max(60L, ttlSeconds);
            Long result = stringRedisTemplate.execute(
                    COMMIT_ANCHOR_SCRIPT,
                    Collections.singletonList(key),
                    String.valueOf(Math.max(0L, expectedGen)),
                    String.valueOf(Math.max(0L, expectedSid)),
                    String.valueOf(actualSid),
                    String.valueOf(Math.max(1, tierLevel)),
                    slow ? "1" : "0",
                    String.valueOf(safeTtl),
                    String.valueOf(System.currentTimeMillis()));
            if (result == null) {
                return AnchorWriteOutcome.STALE_REJECTED;
            }
            return switch (result.intValue()) {
                case 1 -> AnchorWriteOutcome.CREATED;
                case 2 -> AnchorWriteOutcome.REFRESHED;
                case 3 -> AnchorWriteOutcome.MIGRATED;
                default -> AnchorWriteOutcome.STALE_REJECTED;
            };
        } catch (RuntimeException e) {
            recordRedisDegraded("stickiness");
            log.debug("[llm-routing] 提交 v2 动态粘性锚点失败（不影响主响应）: tenantId={}, source={}",
                    tenantId, identity.metricSourceTag(), e);
            return AnchorWriteOutcome.DEGRADED;
        }
    }

    /**
     * 原粘性模型故障且未成功切换至健康模型时，以 CAS 原子写入墓碑态（{@code sid=0, gen+1}），
     * 独立保护 TTL 钳位在 {@code [300s, 600s]} 内以覆盖上游 120s 超时窗口。
     */
    public AnchorWriteOutcome invalidateDynamicAnchor(Long tenantId, Long apiKeyId, String groupSegment,
                                                      SessionIdentity identity,
                                                      long expectedGen, long failedSid,
                                                      int policyTtlSeconds) {
        if (stringRedisTemplate == null || tenantId == null || apiKeyId == null
                || groupSegment == null || identity == null || !identity.isSoftStickiness()
                || expectedGen <= 0L || failedSid <= 0L) {
            return AnchorWriteOutcome.INVALIDATE_SKIPPED;
        }
        try {
            String key = dynamicKey(tenantId, apiKeyId, groupSegment, identity);
            long tombstoneTtlSec = computeTombstoneTtlSeconds(policyTtlSeconds);
            Long result = stringRedisTemplate.execute(
                    INVALIDATE_ANCHOR_SCRIPT,
                    Collections.singletonList(key),
                    String.valueOf(expectedGen),
                    String.valueOf(failedSid),
                    String.valueOf(tombstoneTtlSec),
                    String.valueOf(System.currentTimeMillis()));
            return Long.valueOf(1L).equals(result)
                    ? AnchorWriteOutcome.INVALIDATED : AnchorWriteOutcome.INVALIDATE_SKIPPED;
        } catch (RuntimeException e) {
            recordRedisDegraded("stickiness");
            log.debug("[llm-routing] 写入 v2 动态粘性墓碑失败（忽略以保护失败归因）: tenantId={}, source={}",
                    tenantId, identity.metricSourceTag(), e);
            return AnchorWriteOutcome.DEGRADED;
        }
    }

    /**
     * 查找 Responses API {@code previous_response_id} 强绑定记录（严格 Fail-Closed：Redis 不可用必须抛异常禁止跨模）。
     *
     * @throws ResponsesBindingStoreException 当 Redis 模板未配置或访问异常时抛出
     */
    public Optional<ResponsesBinding> lookupResponsesBinding(Long tenantId, Long apiKeyId, String responseId) {
        if (tenantId == null || apiKeyId == null || responseId == null || responseId.isBlank()) {
            return Optional.empty();
        }
        if (stringRedisTemplate == null) {
            throw new ResponsesBindingStoreException("Redis 未就绪，无法校验 Responses 响应链绑定");
        }
        try {
            String raw = stringRedisTemplate.opsForValue().get(responsesBindingKey(tenantId, apiKeyId, responseId));
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            JSONObject obj = JSON.parseObject(raw);
            if (obj == null) {
                return Optional.empty();
            }
            Long sid = obj.getLong("sid");
            if (sid == null || sid <= 0L) {
                return Optional.empty();
            }
            return Optional.of(new ResponsesBinding(sid, obj.getString("p"), obj.getString("m")));
        } catch (RuntimeException e) {
            recordRedisDegraded("responses_binding");
            throw new ResponsesBindingStoreException("查询 Responses 响应链绑定失败", e);
        }
    }

    /**
     * 写入 Responses API {@code response_id -> (serviceId, provider, modelName)} 强绑定（旁路写入，Redis 异常仅告警不覆盖主响应）。
     *
     * @return {@code true} 表示写入成功；{@code false} 表示因 Redis 不可用或参数缺失跳过/失败
     */
    public boolean saveResponsesBinding(Long tenantId, Long apiKeyId, String responseId,
                                        long serviceId, String provider, String modelName,
                                        long ttlSeconds) {
        if (stringRedisTemplate == null || tenantId == null || apiKeyId == null
                || responseId == null || responseId.isBlank() || serviceId <= 0L) {
            return false;
        }
        try {
            String key = responsesBindingKey(tenantId, apiKeyId, responseId);
            JSONObject payload = new JSONObject();
            payload.put("sid", serviceId);
            if (provider != null) {
                payload.put("p", provider);
            }
            if (modelName != null) {
                payload.put("m", modelName);
            }
            stringRedisTemplate.opsForValue().set(
                    key, payload.toJSONString(), Math.max(60L, ttlSeconds), TimeUnit.SECONDS);
            return true;
        } catch (RuntimeException e) {
            recordRedisDegraded("responses_binding");
            log.warn("[llm-routing] 写入 Responses 响应链绑定失败（不影响本轮成功响应）: tenantId={}, serviceId={}",
                    tenantId, serviceId, e);
            return false;
        }
    }

    /** 当强绑定穿透执行遇上游实时 HTTP 404 时立即清理无效绑定键（安全旁路操作）。 */
    public void deleteResponsesBinding(Long tenantId, Long apiKeyId, String responseId) {
        if (stringRedisTemplate == null || tenantId == null || apiKeyId == null
                || responseId == null || responseId.isBlank()) {
            return;
        }
        try {
            stringRedisTemplate.delete(responsesBindingKey(tenantId, apiKeyId, responseId));
        } catch (RuntimeException e) {
            recordRedisDegraded("responses_binding");
            log.debug("[llm-routing] 清理失效 Responses 绑定键失败（忽略）: tenantId={}", tenantId, e);
        }
    }

    /** 计算墓碑独立保护 TTL：{@code max(300s, min(policyTtl, 600s))}，覆盖上游 120s 超时窗口。 */
    public static long computeTombstoneTtlSeconds(int policyTtlSeconds) {
        long clamped = Math.min(Math.max(60L, policyTtlSeconds), MAX_TOMBSTONE_TTL_SECONDS);
        return Math.max(MIN_TOMBSTONE_TTL_SECONDS, clamped);
    }

    static String staticKey(Long tenantId, Long apiKeyId, String groupSegment, String sessionId) {
        return RedisKeyConstant.LLM_ROUTING_STICKY_KEY
                + tenantId + ":" + apiKeyId + ":" + groupSegment + ":" + sha256(sessionId);
    }

    static String dynamicKey(Long tenantId, Long apiKeyId, String groupSegment, SessionIdentity identity) {
        return RedisKeyConstant.LLM_ROUTING_STICKY_V2_KEY
                + tenantId + ":" + apiKeyId + ":" + groupSegment + ":"
                + identity.keySegment() + ":" + sha256(identity.key());
    }

    static String responsesBindingKey(Long tenantId, Long apiKeyId, String responseId) {
        return RedisKeyConstant.LLM_ROUTING_RESPONSES_BINDING_KEY
                + tenantId + ":" + apiKeyId + ":" + sha256(responseId);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不支持 SHA-256", e);
        }
    }

    private static long parseLong(Object raw, long fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(raw));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private void recordRedisDegraded(String component) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.redis.degraded", "component", component).increment();
        }
    }

    /** STATIC 模式 v1 锚点解析结果。 */
    public record StaticAnchor(long serviceId, int tierLevel) {
    }

    /** Responses 强绑定记录（含 provider 与 modelName 用于核验配置漂移）。 */
    public record ResponsesBinding(long serviceId, String provider, String modelName) {
    }

    /** v2 软粘性锚点原子写/失效结果枚举（与监控指标标签严格对齐）。 */
    public enum AnchorWriteOutcome {
        CREATED("created"),
        REFRESHED("refreshed"),
        MIGRATED("migrated"),
        STALE_REJECTED("stale_rejected"),
        INVALIDATED("invalidated"),
        INVALIDATE_SKIPPED("invalidate_skipped"),
        DEGRADED(null);

        private final String metricTag;

        AnchorWriteOutcome(String metricTag) {
            this.metricTag = metricTag;
        }

        public String metricTag() {
            return metricTag;
        }
    }

    /** Responses 强绑定查找遇 Redis 基础设施故障时的 Fail-Closed 异常。 */
    public static final class ResponsesBindingStoreException extends RuntimeException {
        public ResponsesBindingStoreException(String message) {
            super(message);
        }

        public ResponsesBindingStoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
