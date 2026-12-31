package com.yonagi.verse.modules.llm.infra.routing;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.ServerException;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 智能路由影子模式（Shadow Mode）按日聚合统计 Redis 存储器。
 *
 * <p>严格遵守零 DB 写入干扰不变量（INV-03）：</p>
 * <ul>
 *     <li>单 Key 原子 Lua 脚本写入按租户×日期（{@code Asia/Shanghai}）分桶的 Redis Hash，TTL 35 天自动过期；</li>
 *     <li>仅当实际模型与影子模型均具备有效非负定价时才计入双边费用（以整数微元 {@code microFen = round(fen * 10000)} 累加防浮点误差）；</li>
 *     <li>仅对分歧样本（{@code actualServiceId != shadowServiceId}）记录迁移对，每日上限 32 对（总字段 ≤ 117，约 4~5KB），溢出归并至 {@code OTHER}。</li>
 * </ul>
 */
@Slf4j
@Component
public class LlmRoutingShadowStatsStore {

    /** 1 分 = 10,000 微元（确保小数费用精确整数累加无漂移）。 */
    public static final long MICRO_FEN_SCALE = 10_000L;
    /** 每日单租户最多独立追踪的分歧迁移对数（每对 3 字段，加上基础字段与 OTHER 严格 <= 117 字段）。 */
    public static final int MAX_DAILY_DIVERGENT_PAIRS = 32;
    /** 日桶键过期时间（35 天，秒）。 */
    public static final long DAILY_TTL_SECONDS = 35L * 86_400L;
    /** 重置清理覆盖向前 1 天 + 向后 36 天共 38 个日桶（容忍节点间轻微时钟偏差）。 */
    private static final int RESET_PAST_DAYS = 36;
    private static final int RESET_FUTURE_DAYS = 1;

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter KEY_DATE_FMT = DateTimeFormatter.BASIC_ISO_DATE;

    private static final String FIELD_SAMPLES = "samples";
    private static final String FIELD_MATCHED = "matched";
    private static final String FIELD_DIVERGED = "diverged";
    private static final String FIELD_PRICED = "priced";
    private static final String FIELD_ACTUAL_MICRO_FEN = "actualMicroFen";
    private static final String FIELD_SHADOW_MICRO_FEN = "shadowMicroFen";
    private static final String FIELD_LATENCY_SUM_MS = "latencySumMs";
    private static final String FIELD_PAIR_COUNT = "pairCount";
    private static final String PREFIX_TIER = "tier:";
    private static final String PREFIX_PAIR_COUNT = "pc:";
    private static final String PREFIX_PAIR_ACTUAL = "pa:";
    private static final String PREFIX_PAIR_SHADOW = "ps:";
    private static final String PAIR_OTHER = "OTHER";

    private static final DefaultRedisScript<Long> RECORD_SAMPLE_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local matched = tonumber(ARGV[1]) or 0
            local bothPriced = tonumber(ARGV[2]) or 0
            local actualMicro = tonumber(ARGV[3]) or 0
            local shadowMicro = tonumber(ARGV[4]) or 0
            local latencyMs = tonumber(ARGV[5]) or 0
            local tier = ARGV[6] or 'UNKNOWN'
            local pairKey = ARGV[7] or ''
            local maxPairs = tonumber(ARGV[8]) or 32
            local ttlSec = tonumber(ARGV[9]) or 3024000

            redis.call('HINCRBY', key, 'samples', 1)
            if matched == 1 then
              redis.call('HINCRBY', key, 'matched', 1)
            else
              redis.call('HINCRBY', key, 'diverged', 1)
            end
            if latencyMs > 0 then
              redis.call('HINCRBY', key, 'latencySumMs', latencyMs)
            end
            redis.call('HINCRBY', key, 'tier:' .. tier, 1)

            if bothPriced == 1 then
              redis.call('HINCRBY', key, 'priced', 1)
              redis.call('HINCRBY', key, 'actualMicroFen', actualMicro)
              redis.call('HINCRBY', key, 'shadowMicroFen', shadowMicro)
            end

            if matched == 0 and pairKey ~= '' then
              local targetPair = pairKey
              local existing = redis.call('HEXISTS', key, 'pc:' .. pairKey)
              if existing == 0 then
                local curPairs = tonumber(redis.call('HGET', key, 'pairCount') or '0') or 0
                if curPairs < maxPairs then
                  redis.call('HINCRBY', key, 'pairCount', 1)
                else
                  targetPair = 'OTHER'
                end
              end
              redis.call('HINCRBY', key, 'pc:' .. targetPair, 1)
              if bothPriced == 1 then
                redis.call('HINCRBY', key, 'pa:' .. targetPair, actualMicro)
                redis.call('HINCRBY', key, 'ps:' .. targetPair, shadowMicro)
              end
            end

            redis.call('EXPIRE', key, ttlSec)
            return 1
            """, Long.class);

    private final StringRedisTemplate stringRedisTemplate;
    private volatile MeterRegistry meterRegistry;

    @Autowired
    public LlmRoutingShadowStatsStore(@Autowired(required = false) StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * 原子累加单次影子对比样本（静默容错，绝不向主链路或调用方抛出异常）。
     */
    public void recordSample(Long tenantId,
                             Instant occurredAt,
                             Long actualServiceId,
                             Long shadowServiceId,
                             String complexityTier,
                             long routeLatencyMs,
                             Double actualCostFen,
                             Double shadowCostFen) {
        if (stringRedisTemplate == null || tenantId == null || actualServiceId == null || shadowServiceId == null) {
            return;
        }
        LocalDate day = (occurredAt == null ? Instant.now() : occurredAt).atZone(SHANGHAI).toLocalDate();
        boolean matched = actualServiceId.equals(shadowServiceId);
        boolean bothPriced = isValidNonNegative(actualCostFen) && isValidNonNegative(shadowCostFen);
        long actualMicro = bothPriced ? toMicroFen(actualCostFen) : 0L;
        long shadowMicro = bothPriced ? toMicroFen(shadowCostFen) : 0L;
        long safeLatency = Math.max(0L, routeLatencyMs);
        String safeTier = complexityTier == null || complexityTier.isBlank() ? "UNKNOWN" : complexityTier.trim();
        String pairKey = !matched ? actualServiceId + ":" + shadowServiceId : "";

        try {
            stringRedisTemplate.execute(
                    RECORD_SAMPLE_SCRIPT,
                    Collections.singletonList(dailyKey(tenantId, day)),
                    matched ? "1" : "0",
                    bothPriced ? "1" : "0",
                    String.valueOf(actualMicro),
                    String.valueOf(shadowMicro),
                    String.valueOf(safeLatency),
                    safeTier,
                    pairKey,
                    String.valueOf(MAX_DAILY_DIVERGENT_PAIRS),
                    String.valueOf(DAILY_TTL_SECONDS));
        } catch (RuntimeException e) {
            recordRedisDegraded();
            log.debug("[llm-routing-shadow] 写入影子统计失败（已降级忽略）: tenantId={}", tenantId, e);
        }
    }

    /**
     * 通过单次 Redis Pipeline 批量读取指定租户近 {@code days}（1~30）天（含今日，Asia/Shanghai）的日桶统计。
     */
    @SuppressWarnings("unchecked")
    public ShadowWindowSnapshot readWindow(Long tenantId, int days) {
        int safeDays = Math.max(1, Math.min(30, days));
        LocalDate today = LocalDate.now(SHANGHAI);
        List<LocalDate> dates = new ArrayList<>(safeDays);
        for (int i = safeDays - 1; i >= 0; i--) {
            dates.add(today.minusDays(i));
        }
        if (stringRedisTemplate == null || tenantId == null) {
            return ShadowWindowSnapshot.empty(dates, stringRedisTemplate == null);
        }
        try {
            List<Object> pipelined = stringRedisTemplate.executePipelined(new SessionCallback<Object>() {
                @Override
                public <K, V> Object execute(RedisOperations<K, V> operations) throws DataAccessException {
                    RedisOperations<String, String> stringOps = (RedisOperations<String, String>) operations;
                    for (LocalDate date : dates) {
                        stringOps.opsForHash().entries(dailyKey(tenantId, date));
                    }
                    return null;
                }
            });
            if (pipelined == null || pipelined.size() != dates.size()) {
                return ShadowWindowSnapshot.empty(dates, true);
            }
            List<DailyBucket> buckets = new ArrayList<>(dates.size());
            for (int i = 0; i < dates.size(); i++) {
                Object raw = pipelined.get(i);
                Map<?, ?> hash = raw instanceof Map<?, ?> map ? map : Map.of();
                buckets.add(parseBucket(dates.get(i), hash));
            }
            return new ShadowWindowSnapshot(List.copyOf(buckets), false);
        } catch (RuntimeException e) {
            recordRedisDegraded();
            log.warn("[llm-routing-shadow] 读取影子统计失败，已降级返回空报表: tenantId={}", tenantId, e);
            return ShadowWindowSnapshot.empty(dates, true);
        }
    }

    /**
     * 清空指定租户近 38 天（{@code [today+1, today-36]}）的影子统计日桶。
     *
     * <p>调用方必须在数据库事务外调用本方法；Redis 故障时显式抛 {@link ServerException} 供重试。</p>
     */
    public void reset(Long tenantId) {
        if (tenantId == null) {
            return;
        }
        if (stringRedisTemplate == null) {
            throw new ServerException("影子评估统计存储暂不可用，请稍后重试", BaseErrorCode.SERVICE_ERROR);
        }
        LocalDate today = LocalDate.now(SHANGHAI);
        List<String> keys = new ArrayList<>(RESET_PAST_DAYS + RESET_FUTURE_DAYS + 1);
        for (int offset = -RESET_PAST_DAYS; offset <= RESET_FUTURE_DAYS; offset++) {
            keys.add(dailyKey(tenantId, today.plusDays(offset)));
        }
        try {
            // 使用 Pipeline 逐键删除，兼顾单次网络往返与 Redis Cluster 跨槽兼容（避免多 Key DEL 触发 CROSSSLOT）。
            stringRedisTemplate.executePipelined(new SessionCallback<Object>() {
                @Override
                @SuppressWarnings("unchecked")
                public <K, V> Object execute(RedisOperations<K, V> operations) throws DataAccessException {
                    RedisOperations<String, String> stringOps = (RedisOperations<String, String>) operations;
                    for (String key : keys) {
                        stringOps.delete(key);
                    }
                    return null;
                }
            });
        } catch (RuntimeException e) {
            recordRedisDegraded();
            throw new ServerException("重置影子评估统计失败，请稍后重试", e, BaseErrorCode.SERVICE_ERROR);
        }
    }

    static String dailyKey(Long tenantId, LocalDate date) {
        return RedisKeyConstant.LLM_ROUTING_SHADOW_STATS_KEY + tenantId + ":" + KEY_DATE_FMT.format(date);
    }

    static long toMicroFen(double costFen) {
        return Math.max(0L, Math.round(costFen * MICRO_FEN_SCALE));
    }

    private static boolean isValidNonNegative(Double value) {
        return value != null && Double.isFinite(value) && value >= 0.0D;
    }

    private DailyBucket parseBucket(LocalDate date, Map<?, ?> raw) {
        if (raw == null || raw.isEmpty()) {
            return DailyBucket.empty(date);
        }
        long samples = parseLong(raw.get(FIELD_SAMPLES));
        long matched = parseLong(raw.get(FIELD_MATCHED));
        long diverged = parseLong(raw.get(FIELD_DIVERGED));
        long priced = parseLong(raw.get(FIELD_PRICED));
        long actualMicro = parseLong(raw.get(FIELD_ACTUAL_MICRO_FEN));
        long shadowMicro = parseLong(raw.get(FIELD_SHADOW_MICRO_FEN));
        long latencySum = parseLong(raw.get(FIELD_LATENCY_SUM_MS));

        Map<String, Long> tiers = new LinkedHashMap<>();
        Map<String, PairAccum> pairs = new HashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            String field = String.valueOf(entry.getKey());
            long val = parseLong(entry.getValue());
            if (field.startsWith(PREFIX_TIER)) {
                if (val > 0L) {
                    tiers.put(field.substring(PREFIX_TIER.length()), val);
                }
            } else if (field.startsWith(PREFIX_PAIR_COUNT)) {
                String id = field.substring(PREFIX_PAIR_COUNT.length());
                pairs.computeIfAbsent(id, ignored -> new PairAccum()).count += val;
            } else if (field.startsWith(PREFIX_PAIR_ACTUAL)) {
                String id = field.substring(PREFIX_PAIR_ACTUAL.length());
                pairs.computeIfAbsent(id, ignored -> new PairAccum()).actualMicro += val;
            } else if (field.startsWith(PREFIX_PAIR_SHADOW)) {
                String id = field.substring(PREFIX_PAIR_SHADOW.length());
                pairs.computeIfAbsent(id, ignored -> new PairAccum()).shadowMicro += val;
            }
        }
        Map<String, PairBucket> immutablePairs = new HashMap<>(pairs.size());
        pairs.forEach((k, v) -> {
            if (v.count > 0L) {
                immutablePairs.put(k, new PairBucket(k, PAIR_OTHER.equals(k), v.count, v.actualMicro, v.shadowMicro));
            }
        });
        return new DailyBucket(date, samples, matched, diverged, priced, actualMicro, shadowMicro, latencySum,
                Map.copyOf(tiers), Map.copyOf(immutablePairs));
    }

    private static long parseLong(Object raw) {
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(raw));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private void recordRedisDegraded() {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.redis.degraded", "component", "shadow_stats").increment();
        }
    }

    private static final class PairAccum {
        private long count;
        private long actualMicro;
        private long shadowMicro;
    }

    /** 窗口聚合原始日桶快照。 */
    public record ShadowWindowSnapshot(List<DailyBucket> buckets, boolean degraded) {
        static ShadowWindowSnapshot empty(List<LocalDate> dates, boolean degraded) {
            List<DailyBucket> list = dates.stream().map(DailyBucket::empty).toList();
            return new ShadowWindowSnapshot(list, degraded);
        }
    }

    /** 单个自然日桶聚合数据。 */
    public record DailyBucket(
            LocalDate date,
            long samples,
            long matched,
            long diverged,
            long priced,
            long actualMicroFen,
            long shadowMicroFen,
            long latencySumMs,
            Map<String, Long> complexityCounts,
            Map<String, PairBucket> divergentPairs) {
        static DailyBucket empty(LocalDate date) {
            return new DailyBucket(date, 0L, 0L, 0L, 0L, 0L, 0L, 0L, Map.of(), Map.of());
        }
    }

    /** 单个分歧迁移对统计项。 */
    public record PairBucket(
            String pairKey,
            boolean otherBucket,
            long count,
            long actualMicroFen,
            long shadowMicroFen) {
    }
}
