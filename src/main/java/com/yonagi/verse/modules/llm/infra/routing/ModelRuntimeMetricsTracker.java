package com.yonagi.verse.modules.llm.infra.routing;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.yonagi.verse.common.config.SchedulingConfig;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.service.UpstreamFailureException;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 智能路由模型运行时延迟与健康遥测追踪器。
 *
 * <p>热路径仅做极短同步本地原子更新与单次 Pipeline 批量拉取；后台通过 {@link SchedulingConfig#RELAY_SCHEDULER}
 * 使用单 Key 原子 Lua 增量合并脚本将活跃变更同步至 Redis Hash，确保多实例并发刷新不覆写冷却与失败率；
 * 本地与远端缓存均采用有界 LRU+TTL 容量约束，Redis 不可用时无缝退化回本地内存指标。</p>
 */
@Slf4j
@Component
public class ModelRuntimeMetricsTracker {

    private static final String FIELD_EWMA_TTFT = "ttft";
    private static final String FIELD_EWMA_E2E = "e2e";
    private static final String FIELD_SAMPLES = "samples";
    private static final String FIELD_TOTAL_SAMPLES = "totalSamples";
    private static final String FIELD_SUCCESS_COUNT = "succ";
    private static final String FIELD_FAILURE_COUNT = "fail";
    private static final String FIELD_SUCCESS_RATE = "sr";
    private static final String FIELD_COOLDOWN_UNTIL = "cdUntil";
    private static final String FIELD_LAST_CD_END = "lastCdEnd";
    private static final String FIELD_UPDATED_AT = "updatedAt";

    private static final double MIN_RAMP_FACTOR = 0.60D;
    private static final long REMOTE_REFRESH_INTERVAL_MS = 2_000L;
    private static final long REMOTE_FAILURE_BACKOFF_MS = 5_000L;
    private static final int MIN_TRACKED_SERVICES = 100;

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> MERGE_METRICS_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local deltaSucc = tonumber(ARGV[1]) or 0
            local deltaFail = tonumber(ARGV[2]) or 0
            local argTtft = tonumber(ARGV[3]) or 0
            local argE2e = tonumber(ARGV[4]) or 0
            local argCdUntil = tonumber(ARGV[5]) or 0
            local argLastCdEnd = tonumber(ARGV[6]) or 0
            local now = tonumber(ARGV[7]) or 0
            local windowMs = tonumber(ARGV[8]) or 300000
            local ttlSec = tonumber(ARGV[9]) or 300
            local alpha = tonumber(ARGV[10]) or 0.2

            local cur = redis.call('HMGET', key, 'succ', 'fail', 'ttft', 'e2e', 'cdUntil', 'lastCdEnd', 'winStart', 'updatedAt')
            local succ = tonumber(cur[1]) or 0
            local fail = tonumber(cur[2]) or 0
            local ttft = tonumber(cur[3]) or 0
            local e2e = tonumber(cur[4]) or 0
            local cdUntil = tonumber(cur[5]) or 0
            local lastCdEnd = tonumber(cur[6]) or 0
            local winStart = tonumber(cur[7]) or 0

            if winStart <= 0 then
              winStart = now
            elseif now - winStart >= windowMs then
              local periods = math.floor((now - winStart) / windowMs)
              if periods >= 10 then
                succ = 0
                fail = 0
              else
                for _ = 1, periods do
                  succ = math.floor(succ / 2)
                  fail = math.floor(fail / 2)
                end
              end
              winStart = now
            end

            succ = succ + deltaSucc
            fail = fail + deltaFail

            if argCdUntil > cdUntil then cdUntil = argCdUntil end
            if argLastCdEnd > lastCdEnd then lastCdEnd = argLastCdEnd end

            if deltaSucc > 0 then
              if argTtft > 0 then
                if ttft <= 0 then
                  ttft = argTtft
                else
                  ttft = math.floor(alpha * argTtft + (1 - alpha) * ttft + 0.5)
                end
              end
              if argE2e > 0 then
                if e2e <= 0 then
                  e2e = argE2e
                else
                  e2e = math.floor(alpha * argE2e + (1 - alpha) * e2e + 0.5)
                end
              end
            end

            local total = succ + fail
            local sr = 1.0
            if total > 0 then
              sr = math.floor((succ / total) * 10000 + 0.5) / 10000
            end

            redis.call('HSET', key,
              'succ', tostring(succ),
              'fail', tostring(fail),
              'samples', tostring(succ),
              'totalSamples', tostring(total),
              'sr', tostring(sr),
              'ttft', tostring(ttft),
              'e2e', tostring(e2e),
              'cdUntil', tostring(cdUntil),
              'lastCdEnd', tostring(lastCdEnd),
              'winStart', tostring(winStart),
              'updatedAt', tostring(now))
            redis.call('EXPIRE', key, ttlSec)
            return {tostring(ttft), tostring(e2e), tostring(succ), tostring(fail), tostring(sr), tostring(cdUntil), tostring(lastCdEnd), tostring(now)}
            """, List.class);

    private final LlmRoutingProperties properties;
    private final StringRedisTemplate stringRedisTemplate;
    private final Cache<Long, LocalState> localStates;
    private final Cache<Long, RemoteSnapshot> remoteCache;
    private volatile long remoteRetryAfterMs;
    private volatile MeterRegistry meterRegistry;

    @Autowired
    public ModelRuntimeMetricsTracker(LlmRoutingProperties properties,
                                      @Autowired(required = false) StringRedisTemplate stringRedisTemplate) {
        this.properties = properties;
        this.stringRedisTemplate = stringRedisTemplate;
        LlmRoutingProperties.Telemetry cfg = properties.getTelemetry();
        int maxTracked = Math.max(MIN_TRACKED_SERVICES, cfg.getMaxTrackedServices());
        long expireSeconds = Math.max(60L, Math.max(cfg.getWindowSeconds(), cfg.getRedisTtlSeconds()));
        this.localStates = CacheBuilder.newBuilder()
                .maximumSize(maxTracked)
                .expireAfterAccess(expireSeconds, TimeUnit.SECONDS)
                .build();
        this.remoteCache = CacheBuilder.newBuilder()
                .maximumSize(maxTracked)
                .expireAfterWrite(expireSeconds, TimeUnit.SECONDS)
                .build();
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * 记录一次上游调用成功与耗时（流式记录 TTFT 与 E2E，同步可传 {@code ttftMs = 0}）。
     */
    public void recordSuccess(Long serviceId, long ttftMs, long e2eMs) {
        if (serviceId == null) {
            return;
        }
        long now = System.currentTimeMillis();
        LocalState state = localStates.asMap().computeIfAbsent(serviceId, ignored -> new LocalState(now));
        state.recordSuccess(ttftMs, e2eMs, now, properties.getTelemetry());
    }

    /**
     * 记录一次上游调用失败，按 HTTP 状态码精准区分 429 冷却、401/403 凭证冷却、5xx 健康失败与客户端 4xx 忽略。
     */
    public void recordFailure(Long serviceId, UpstreamFailureException failure) {
        if (serviceId == null || failure == null) {
            return;
        }
        Integer status = failure.getUpstreamStatus();
        // 客户端 400/404/422 等参数错不能污染上游模型健康分
        if (status != null && status >= 400 && status < 500
                && status != 401 && status != 403 && status != 408 && status != 429) {
            return;
        }
        long now = System.currentTimeMillis();
        LocalState state = localStates.asMap().computeIfAbsent(serviceId, ignored -> new LocalState(now));
        LlmRoutingProperties.Telemetry cfg = properties.getTelemetry();
        if (Integer.valueOf(429).equals(status)) {
            state.recordCooldownFailure(now, cfg.getRateLimitCooldownSeconds() * 1_000L, cfg);
        } else if (Integer.valueOf(401).equals(status) || Integer.valueOf(403).equals(status)) {
            state.recordCooldownFailure(now, cfg.getAuthFailureCooldownSeconds() * 1_000L, cfg);
        } else if (failure.isUpstreamHealthFailure()) {
            state.recordServerFailure(now, cfg);
        }
    }

    /**
     * 获取指定服务当前的实时遥测聚合视图（合并本地原子状态与短期缓存的 Redis 集群快照）。
     */
    public TelemetryView snapshot(Long serviceId) {
        if (serviceId == null) {
            return TelemetryView.HEALTHY_EMPTY;
        }
        return snapshotBatch(Collections.singletonList(serviceId))
                .getOrDefault(serviceId, TelemetryView.HEALTHY_EMPTY);
    }

    /**
     * 批量获取多个服务的实时遥测聚合视图；过期远端键通过单次 Redis Pipeline 批量拉取，消除热路径 N+1 RTT。
     *
     * @param serviceIds 候选模型服务 ID 集合
     * @return 按服务 ID 索引的遥测视图映射（永不返回 null）
     */
    public Map<Long, TelemetryView> snapshotBatch(Collection<Long> serviceIds) {
        if (serviceIds == null || serviceIds.isEmpty()) {
            return Map.of();
        }
        Set<Long> uniqueIds = new LinkedHashSet<>();
        for (Long sid : serviceIds) {
            if (sid != null) {
                uniqueIds.add(sid);
            }
        }
        if (uniqueIds.isEmpty()) {
            return Map.of();
        }

        long now = System.currentTimeMillis();
        Map<Long, RemoteSnapshot> resolvedRemotes = new HashMap<>(uniqueIds.size());
        List<Long> staleIds = new ArrayList<>();
        if (stringRedisTemplate != null) {
            boolean allowRemoteFetch = now >= remoteRetryAfterMs;
            for (Long sid : uniqueIds) {
                RemoteSnapshot cached = remoteCache.getIfPresent(sid);
                if (cached != null && now - cached.fetchedAtMs() < REMOTE_REFRESH_INTERVAL_MS) {
                    resolvedRemotes.put(sid, cached);
                } else {
                    if (cached != null) {
                        resolvedRemotes.put(sid, cached);
                    }
                    if (allowRemoteFetch) {
                        staleIds.add(sid);
                    }
                }
            }
            if (!staleIds.isEmpty()) {
                Map<Long, RemoteSnapshot> fetched = fetchRemoteBatch(staleIds, now);
                resolvedRemotes.putAll(fetched);
            }
        }

        LlmRoutingProperties.Telemetry cfg = properties.getTelemetry();
        long windowMs = Math.max(60L, cfg.getWindowSeconds()) * 1_000L;
        long rampWindowMs = cfg.getRecoveryRampSeconds() * 1_000L;
        Map<Long, TelemetryView> result = new HashMap<>(uniqueIds.size());
        for (Long sid : uniqueIds) {
            LocalState local = localStates.getIfPresent(sid);
            RemoteSnapshot remote = resolvedRemotes.get(sid);
            result.put(sid, mergeTelemetry(local, remote, now, windowMs, rampWindowMs, cfg));
        }
        return result;
    }

    /**
     * 后台定时任务（挂载高频 {@link SchedulingConfig#RELAY_SCHEDULER}）：清理过期内存条目并有界原子同步脏遥测至 Redis。
     */
    @Scheduled(fixedDelayString = "${verse.llm.routing.telemetry.sync-delay-ms:3000}",
            scheduler = SchedulingConfig.RELAY_SCHEDULER)
    public void flushDirtyMetricsToRedis() {
        // 无论是否配置 Redis 或启用路由，都先执行有界缓存维护，避免空闲服务长期滞留内存。
        localStates.cleanUp();
        remoteCache.cleanUp();
        if (stringRedisTemplate == null || !properties.isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        LlmRoutingProperties.Telemetry cfg = properties.getTelemetry();
        int limit = Math.max(1, cfg.getSyncBatchLimit());
        long windowMs = Math.max(60L, cfg.getWindowSeconds()) * 1_000L;
        long ttlSeconds = Math.max(30L, cfg.getRedisTtlSeconds());
        double alpha = cfg.getEwmaAlpha() > 0.0D && cfg.getEwmaAlpha() <= 1.0D ? cfg.getEwmaAlpha() : 0.2D;

        List<Map.Entry<Long, LocalState>> dirtyEntries = new ArrayList<>();
        for (Map.Entry<Long, LocalState> entry : localStates.asMap().entrySet()) {
            if (entry.getValue().isDirty()) {
                dirtyEntries.add(entry);
                if (dirtyEntries.size() >= limit) {
                    break;
                }
            }
        }
        for (Map.Entry<Long, LocalState> entry : dirtyEntries) {
            Long serviceId = entry.getKey();
            LocalState state = entry.getValue();
            PendingFlush flush = state.peekDirtyFlush(now, cfg);
            if (flush == null) {
                continue;
            }
            try {
                String key = RedisKeyConstant.LLM_ROUTING_TELEMETRY_KEY + serviceId;
                List<?> merged = stringRedisTemplate.execute(
                        MERGE_METRICS_SCRIPT,
                        Collections.singletonList(key),
                        String.valueOf(flush.deltaSuccess()),
                        String.valueOf(flush.deltaFailure()),
                        String.valueOf(Math.round(flush.ewmaTtftMs())),
                        String.valueOf(Math.round(flush.ewmaE2eMs())),
                        String.valueOf(flush.cooldownUntilMs()),
                        String.valueOf(flush.lastCooldownEndMs()),
                        String.valueOf(now),
                        String.valueOf(windowMs),
                        String.valueOf(ttlSeconds),
                        String.valueOf(alpha));
                state.acknowledgeFlush(flush.deltaSuccess(), flush.deltaFailure(), flush.dirtyVersion());
                RemoteSnapshot updatedRemote = parseLuaResult(merged, now);
                if (updatedRemote != null) {
                    remoteCache.put(serviceId, updatedRemote);
                }
            } catch (RuntimeException e) {
                recordRedisDegraded();
                log.debug("[llm-routing] 同步遥测至 Redis 失败（保留待刷增量并降级本地指标）: serviceId={}", serviceId, e);
                return;
            }
        }
    }

    /** 当前本地状态跟踪条目数（仅供监控与有界性测试断言使用）。 */
    public long localTrackedCount() {
        localStates.cleanUp();
        return localStates.size();
    }

    /** 当前远端缓存条目数（仅供监控与有界性测试断言使用）。 */
    public long remoteCachedCount() {
        remoteCache.cleanUp();
        return remoteCache.size();
    }

    private TelemetryView mergeTelemetry(LocalState local,
                                         RemoteSnapshot remote,
                                         long now,
                                         long windowMs,
                                         long rampWindowMs,
                                         LlmRoutingProperties.Telemetry cfg) {
        double ttft = 0.0D;
        double e2e = 0.0D;
        long localSucc = 0L;
        long localFail = 0L;
        long pendingSucc = 0L;
        long pendingFail = 0L;
        long cooldownUntil = 0L;
        long lastCooldownEnd = 0L;

        if (local != null) {
            LocalSnapshot snap = local.snapshot(now, cfg);
            ttft = snap.ewmaTtftMs();
            e2e = snap.ewmaE2eMs();
            localSucc = snap.successCount();
            localFail = snap.failureCount();
            pendingSucc = snap.pendingSuccessDelta();
            pendingFail = snap.pendingFailureDelta();
            cooldownUntil = snap.cooldownUntilMs();
            lastCooldownEnd = snap.lastCooldownEndMs();
        }

        long effSucc = localSucc;
        long effFail = localFail;
        boolean remoteFresh = remote != null
                && remote.updatedAtMs() > 0L
                && now - remote.updatedAtMs() <= windowMs;
        if (remoteFresh) {
            cooldownUntil = Math.max(cooldownUntil, remote.cooldownUntilMs());
            lastCooldownEnd = Math.max(lastCooldownEnd, remote.lastCooldownEndMs());
            effSucc = Math.max(localSucc, remote.successCount() + pendingSucc);
            effFail = Math.max(localFail, remote.failureCount() + pendingFail);
            if (remote.successCount() > localSucc) {
                if (remote.ewmaTtftMs() > 0.0D) {
                    ttft = remote.ewmaTtftMs();
                }
                if (remote.ewmaE2eMs() > 0.0D) {
                    e2e = remote.ewmaE2eMs();
                }
            } else {
                if (ttft <= 0.0D && remote.ewmaTtftMs() > 0.0D) {
                    ttft = remote.ewmaTtftMs();
                }
                if (e2e <= 0.0D && remote.ewmaE2eMs() > 0.0D) {
                    e2e = remote.ewmaE2eMs();
                }
            }
        }

        long total = effSucc + effFail;
        double successRate = total == 0L ? 1.0D : (double) effSucc / (double) total;
        if (remoteFresh && total == 0L && remote.successRate() < successRate) {
            successRate = remote.successRate();
        }

        long cooldownRemaining = Math.max(0L, cooldownUntil - now);
        double rampFactor = computeRampFactor(now, cooldownRemaining, lastCooldownEnd, rampWindowMs);
        // TelemetryView.samples 保持为有效延迟成功样本数，避免失败次数误触发延迟 EWMA 最小样本门槛。
        return new TelemetryView(ttft, e2e, effSucc, successRate, cooldownRemaining, rampFactor);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, RemoteSnapshot> fetchRemoteBatch(List<Long> staleIds, long now) {
        try {
            List<Object> pipelined = stringRedisTemplate.executePipelined(new SessionCallback<Object>() {
                @Override
                public <K, V> Object execute(RedisOperations<K, V> operations) throws DataAccessException {
                    RedisOperations<String, String> stringOps = (RedisOperations<String, String>) operations;
                    for (Long sid : staleIds) {
                        stringOps.opsForHash().entries(RedisKeyConstant.LLM_ROUTING_TELEMETRY_KEY + sid);
                    }
                    return null;
                }
            });
            if (pipelined == null || pipelined.size() != staleIds.size()) {
                return Map.of();
            }
            Map<Long, RemoteSnapshot> fetched = new HashMap<>(staleIds.size());
            for (int i = 0; i < staleIds.size(); i++) {
                Long sid = staleIds.get(i);
                Object item = pipelined.get(i);
                RemoteSnapshot parsed = item instanceof Map<?, ?> rawMap && !rawMap.isEmpty()
                        ? parseRemoteHash(rawMap, now)
                        : RemoteSnapshot.empty(now);
                remoteCache.put(sid, parsed);
                fetched.put(sid, parsed);
            }
            remoteRetryAfterMs = 0L;
            return fetched;
        } catch (RuntimeException e) {
            // Redis 故障期间启用短期进程级退避，避免每次智能路由都在同步热路径硬扛超时 RTT。
            remoteRetryAfterMs = now + REMOTE_FAILURE_BACKOFF_MS;
            recordRedisDegraded();
            return Map.of();
        }
    }

    private RemoteSnapshot parseRemoteHash(Map<?, ?> raw, long now) {
        double ttft = parseDouble(raw.get(FIELD_EWMA_TTFT), 0.0D);
        double e2e = parseDouble(raw.get(FIELD_EWMA_E2E), 0.0D);
        long samples = parseLong(raw.get(FIELD_SAMPLES), 0L);
        double sr = parseDouble(raw.get(FIELD_SUCCESS_RATE), 1.0D);
        long succ = raw.containsKey(FIELD_SUCCESS_COUNT)
                ? parseLong(raw.get(FIELD_SUCCESS_COUNT), samples) : samples;
        long fail;
        if (raw.containsKey(FIELD_FAILURE_COUNT)) {
            fail = parseLong(raw.get(FIELD_FAILURE_COUNT), 0L);
        } else if (raw.containsKey(FIELD_TOTAL_SAMPLES)) {
            long total = parseLong(raw.get(FIELD_TOTAL_SAMPLES), succ);
            fail = Math.max(0L, total - succ);
        } else if (succ > 0L && sr > 0.0D && sr < 1.0D) {
            fail = Math.max(0L, Math.round(succ / sr) - succ);
        } else {
            fail = 0L;
        }
        return new RemoteSnapshot(
                ttft,
                e2e,
                succ,
                fail,
                sr,
                parseLong(raw.get(FIELD_COOLDOWN_UNTIL), 0L),
                parseLong(raw.get(FIELD_LAST_CD_END), 0L),
                parseLong(raw.get(FIELD_UPDATED_AT), 0L),
                now);
    }

    private RemoteSnapshot parseLuaResult(List<?> merged, long now) {
        if (merged == null || merged.size() < 8) {
            return null;
        }
        return new RemoteSnapshot(
                parseDouble(merged.get(0), 0.0D),
                parseDouble(merged.get(1), 0.0D),
                parseLong(merged.get(2), 0L),
                parseLong(merged.get(3), 0L),
                parseDouble(merged.get(4), 1.0D),
                parseLong(merged.get(5), 0L),
                parseLong(merged.get(6), 0L),
                parseLong(merged.get(7), now),
                now);
    }

    private double computeRampFactor(long now, long cooldownRemaining, long lastCooldownEnd, long rampWindowMs) {
        if (cooldownRemaining > 0L) {
            return MIN_RAMP_FACTOR;
        }
        if (lastCooldownEnd <= 0L || rampWindowMs <= 0L || now <= lastCooldownEnd) {
            return 1.0D;
        }
        long elapsed = now - lastCooldownEnd;
        if (elapsed >= rampWindowMs) {
            return 1.0D;
        }
        return MIN_RAMP_FACTOR + (1.0D - MIN_RAMP_FACTOR) * ((double) elapsed / (double) rampWindowMs);
    }

    private void recordRedisDegraded() {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.redis.degraded", "component", "telemetry").increment();
        }
    }

    private static double parseDouble(Object raw, double fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            double parsed = Double.parseDouble(String.valueOf(raw));
            return Double.isFinite(parsed) ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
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

    /** 单个服务的聚合遥测视图。 */
    public record TelemetryView(
            /** 首字延迟 EWMA（毫秒）。 */
            double ewmaTtftMs,
            /** 端到端延迟 EWMA（毫秒）。 */
            double ewmaE2eMs,
            /** 有效延迟成功样本计数。 */
            long samples,
            /** 近窗成功率（0~1，综合成功与失败样本）。 */
            double successRate,
            /** 冷却剩余毫秒数。 */
            long cooldownRemainingMs,
            /** 冷却恢复爬坡因子（0.6~1.0）。 */
            double recoveryRampFactor
    ) {
        /** 冷启动健康默认遥测视图。 */
        public static final TelemetryView HEALTHY_EMPTY = new TelemetryView(0.0D, 0.0D, 0L, 1.0D, 0L, 1.0D);
    }

    private record LocalSnapshot(double ewmaTtftMs, double ewmaE2eMs, long successCount, long failureCount,
                                 long pendingSuccessDelta, long pendingFailureDelta,
                                 long cooldownUntilMs, long lastCooldownEndMs) {
    }

    private record PendingFlush(double ewmaTtftMs, double ewmaE2eMs, long deltaSuccess, long deltaFailure,
                                long cooldownUntilMs, long lastCooldownEndMs, long dirtyVersion) {
    }

    private record RemoteSnapshot(double ewmaTtftMs, double ewmaE2eMs, long successCount, long failureCount,
                                  double successRate, long cooldownUntilMs, long lastCooldownEndMs,
                                  long updatedAtMs, long fetchedAtMs) {
        private static RemoteSnapshot empty(long now) {
            return new RemoteSnapshot(0.0D, 0.0D, 0L, 0L, 1.0D, 0L, 0L, 0L, now);
        }
    }

    private static final class LocalState {
        private long windowStartedAt;
        private double ewmaTtftMs;
        private double ewmaE2eMs;
        private long successCount;
        private long failureCount;
        private long pendingSuccessDelta;
        private long pendingFailureDelta;
        private int consecutiveServerErrors;
        private long cooldownUntilMs;
        private long lastCooldownEndMs;
        private long dirtyVersion;
        private volatile boolean dirty;

        private LocalState(long now) {
            this.windowStartedAt = now;
        }

        private synchronized void recordSuccess(long ttftMs, long e2eMs, long now,
                                                LlmRoutingProperties.Telemetry cfg) {
            rotateIfExpired(now, cfg);
            double alpha = cfg.getEwmaAlpha() > 0.0D && cfg.getEwmaAlpha() <= 1.0D ? cfg.getEwmaAlpha() : 0.2D;
            if (ttftMs > 0L) {
                ewmaTtftMs = ewmaTtftMs <= 0.0D ? ttftMs : (alpha * ttftMs + (1.0D - alpha) * ewmaTtftMs);
            }
            if (e2eMs > 0L) {
                ewmaE2eMs = ewmaE2eMs <= 0.0D ? e2eMs : (alpha * e2eMs + (1.0D - alpha) * ewmaE2eMs);
            }
            successCount++;
            pendingSuccessDelta++;
            consecutiveServerErrors = 0;
            dirtyVersion++;
            dirty = true;
        }

        private synchronized void recordCooldownFailure(long now, long cooldownMs,
                                                        LlmRoutingProperties.Telemetry cfg) {
            rotateIfExpired(now, cfg);
            failureCount++;
            pendingFailureDelta++;
            long target = now + Math.max(1_000L, cooldownMs);
            if (target > cooldownUntilMs) {
                cooldownUntilMs = target;
                lastCooldownEndMs = target;
            }
            dirtyVersion++;
            dirty = true;
        }

        private synchronized void recordServerFailure(long now, LlmRoutingProperties.Telemetry cfg) {
            rotateIfExpired(now, cfg);
            failureCount++;
            pendingFailureDelta++;
            consecutiveServerErrors++;
            if (consecutiveServerErrors >= Math.max(1, cfg.getConsecutiveServerErrorThreshold())) {
                long target = now + Math.max(1_000L, cfg.getServerErrorCooldownSeconds() * 1_000L);
                if (target > cooldownUntilMs) {
                    cooldownUntilMs = target;
                    lastCooldownEndMs = target;
                }
            }
            dirtyVersion++;
            dirty = true;
        }

        private synchronized LocalSnapshot snapshot(long now, LlmRoutingProperties.Telemetry cfg) {
            rotateIfExpired(now, cfg);
            return new LocalSnapshot(ewmaTtftMs, ewmaE2eMs, successCount, failureCount,
                    pendingSuccessDelta, pendingFailureDelta, cooldownUntilMs, lastCooldownEndMs);
        }

        private boolean isDirty() {
            return dirty;
        }

        private synchronized PendingFlush peekDirtyFlush(long now, LlmRoutingProperties.Telemetry cfg) {
            if (!dirty) {
                return null;
            }
            rotateIfExpired(now, cfg);
            return new PendingFlush(ewmaTtftMs, ewmaE2eMs, pendingSuccessDelta, pendingFailureDelta,
                    cooldownUntilMs, lastCooldownEndMs, dirtyVersion);
        }

        private synchronized void acknowledgeFlush(long flushedSuccess, long flushedFailure, long flushedVersion) {
            pendingSuccessDelta = Math.max(0L, pendingSuccessDelta - flushedSuccess);
            pendingFailureDelta = Math.max(0L, pendingFailureDelta - flushedFailure);
            if (dirtyVersion == flushedVersion && pendingSuccessDelta == 0L && pendingFailureDelta == 0L) {
                dirty = false;
            }
        }

        private void rotateIfExpired(long now, LlmRoutingProperties.Telemetry cfg) {
            long windowMs = Math.max(60L, cfg.getWindowSeconds()) * 1_000L;
            if (now - windowStartedAt >= windowMs) {
                // 保留折半历史样本实现平滑窗口过渡，防止整点瞬时清零抖动
                successCount = successCount / 2L;
                failureCount = failureCount / 2L;
                pendingSuccessDelta = Math.min(pendingSuccessDelta, successCount);
                pendingFailureDelta = Math.min(pendingFailureDelta, failureCount);
                windowStartedAt = now;
            }
        }
    }
}
