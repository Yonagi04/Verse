package com.yonagi.verse.modules.llm.infra.routing;

import com.yonagi.verse.common.config.SchedulingConfig;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.service.UpstreamFailureException;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * 智能路由模型运行时延迟与健康遥测追踪器。
 *
 * <p>热路径仅做无锁/极短同步本地原子更新（零网络写）；后台通过 {@link SchedulingConfig#RELAY_SCHEDULER}
 * 定期将活跃变更的指标批量同步至 Redis Hash 实现多实例共享，Redis 不可用时无缝退化回本地内存指标。</p>
 */
@Slf4j
@Component
public class ModelRuntimeMetricsTracker {

    private static final String FIELD_EWMA_TTFT = "ttft";
    private static final String FIELD_EWMA_E2E = "e2e";
    private static final String FIELD_SAMPLES = "samples";
    private static final String FIELD_SUCCESS_RATE = "sr";
    private static final String FIELD_COOLDOWN_UNTIL = "cdUntil";
    private static final String FIELD_LAST_CD_END = "lastCdEnd";
    private static final String FIELD_UPDATED_AT = "updatedAt";

    private static final double MIN_RAMP_FACTOR = 0.60D;
    private static final long REMOTE_REFRESH_INTERVAL_MS = 2_000L;

    private final LlmRoutingProperties properties;
    private final StringRedisTemplate stringRedisTemplate;
    private final ConcurrentMap<Long, LocalState> localStates = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, RemoteSnapshot> remoteCache = new ConcurrentHashMap<>();
    private volatile MeterRegistry meterRegistry;

    @Autowired
    public ModelRuntimeMetricsTracker(LlmRoutingProperties properties,
                                      @Autowired(required = false) StringRedisTemplate stringRedisTemplate) {
        this.properties = properties;
        this.stringRedisTemplate = stringRedisTemplate;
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
        LocalState state = localStates.computeIfAbsent(serviceId, ignored -> new LocalState(now));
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
        LocalState state = localStates.computeIfAbsent(serviceId, ignored -> new LocalState(now));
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
        long now = System.currentTimeMillis();
        LocalState local = localStates.get(serviceId);
        RemoteSnapshot remote = readRemoteIfStale(serviceId, now);

        double ttft = 0.0D;
        double e2e = 0.0D;
        long samples = 0L;
        double successRate = 1.0D;
        long cooldownUntil = 0L;
        long lastCooldownEnd = 0L;

        if (local != null) {
            LocalSnapshot snap = local.snapshot(now, properties.getTelemetry());
            ttft = snap.ewmaTtftMs();
            e2e = snap.ewmaE2eMs();
            samples = snap.samples();
            successRate = snap.successRate();
            cooldownUntil = snap.cooldownUntilMs();
            lastCooldownEnd = snap.lastCooldownEndMs();
        }
        if (remote != null && now - remote.updatedAtMs() <= properties.getTelemetry().getWindowSeconds() * 1_000L) {
            cooldownUntil = Math.max(cooldownUntil, remote.cooldownUntilMs());
            lastCooldownEnd = Math.max(lastCooldownEnd, remote.lastCooldownEndMs());
            if (samples < remote.samples()) {
                ttft = remote.ewmaTtftMs() > 0.0D ? remote.ewmaTtftMs() : ttft;
                e2e = remote.ewmaE2eMs() > 0.0D ? remote.ewmaE2eMs() : e2e;
                samples = remote.samples();
                successRate = Math.min(successRate, remote.successRate());
            }
        }

        long cooldownRemaining = Math.max(0L, cooldownUntil - now);
        double rampFactor = computeRampFactor(now, cooldownRemaining, lastCooldownEnd,
                properties.getTelemetry().getRecoveryRampSeconds() * 1_000L);
        return new TelemetryView(ttft, e2e, samples, successRate, cooldownRemaining, rampFactor);
    }

    /**
     * 后台定时任务（挂载高频 {@link SchedulingConfig#RELAY_SCHEDULER}）：有界刷新脏遥测至 Redis Hash。
     */
    @Scheduled(fixedDelayString = "${verse.llm.routing.telemetry.sync-delay-ms:3000}",
            scheduler = SchedulingConfig.RELAY_SCHEDULER)
    public void flushDirtyMetricsToRedis() {
        if (stringRedisTemplate == null || !properties.isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        int limit = Math.max(1, properties.getTelemetry().getSyncBatchLimit());
        long ttlSeconds = Math.max(30L, properties.getTelemetry().getRedisTtlSeconds());
        List<Map.Entry<Long, LocalState>> dirtyEntries = new ArrayList<>();
        for (Map.Entry<Long, LocalState> entry : localStates.entrySet()) {
            if (entry.getValue().isDirty()) {
                dirtyEntries.add(entry);
                if (dirtyEntries.size() >= limit) {
                    break;
                }
            }
        }
        for (Map.Entry<Long, LocalState> entry : dirtyEntries) {
            Long serviceId = entry.getKey();
            LocalSnapshot snap = entry.getValue().consumeDirtySnapshot(now, properties.getTelemetry());
            if (snap == null) {
                continue;
            }
            try {
                String key = RedisKeyConstant.LLM_ROUTING_TELEMETRY_KEY + serviceId;
                Map<String, String> fields = new HashMap<>(8);
                fields.put(FIELD_EWMA_TTFT, String.valueOf(Math.round(snap.ewmaTtftMs())));
                fields.put(FIELD_EWMA_E2E, String.valueOf(Math.round(snap.ewmaE2eMs())));
                fields.put(FIELD_SAMPLES, String.valueOf(snap.samples()));
                fields.put(FIELD_SUCCESS_RATE, String.valueOf(Math.round(snap.successRate() * 10_000.0D) / 10_000.0D));
                fields.put(FIELD_COOLDOWN_UNTIL, String.valueOf(snap.cooldownUntilMs()));
                fields.put(FIELD_LAST_CD_END, String.valueOf(snap.lastCooldownEndMs()));
                fields.put(FIELD_UPDATED_AT, String.valueOf(now));
                stringRedisTemplate.opsForHash().putAll(key, fields);
                stringRedisTemplate.expire(key, ttlSeconds, TimeUnit.SECONDS);
            } catch (RuntimeException e) {
                recordRedisDegraded();
                log.debug("[llm-routing] 同步遥测至 Redis 失败（自动降级本地指标）: serviceId={}", serviceId, e);
                return;
            }
        }
    }

    private RemoteSnapshot readRemoteIfStale(Long serviceId, long now) {
        if (stringRedisTemplate == null) {
            return null;
        }
        RemoteSnapshot cached = remoteCache.get(serviceId);
        if (cached != null && now - cached.fetchedAtMs() < REMOTE_REFRESH_INTERVAL_MS) {
            return cached;
        }
        try {
            String key = RedisKeyConstant.LLM_ROUTING_TELEMETRY_KEY + serviceId;
            Map<Object, Object> raw = stringRedisTemplate.opsForHash().entries(key);
            if (raw == null || raw.isEmpty()) {
                RemoteSnapshot empty = new RemoteSnapshot(0.0D, 0.0D, 0L, 1.0D, 0L, 0L, 0L, now);
                remoteCache.put(serviceId, empty);
                return empty;
            }
            RemoteSnapshot parsed = new RemoteSnapshot(
                    parseDouble(raw.get(FIELD_EWMA_TTFT), 0.0D),
                    parseDouble(raw.get(FIELD_EWMA_E2E), 0.0D),
                    parseLong(raw.get(FIELD_SAMPLES), 0L),
                    parseDouble(raw.get(FIELD_SUCCESS_RATE), 1.0D),
                    parseLong(raw.get(FIELD_COOLDOWN_UNTIL), 0L),
                    parseLong(raw.get(FIELD_LAST_CD_END), 0L),
                    parseLong(raw.get(FIELD_UPDATED_AT), 0L),
                    now);
            remoteCache.put(serviceId, parsed);
            return parsed;
        } catch (RuntimeException e) {
            recordRedisDegraded();
            return cached;
        }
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
            return Double.parseDouble(String.valueOf(raw));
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
            /** 有效样本计数。 */
            long samples,
            /** 近窗成功率（0~1）。 */
            double successRate,
            /** 冷却剩余毫秒数。 */
            long cooldownRemainingMs,
            /** 冷却恢复爬坡因子（0.6~1.0）。 */
            double recoveryRampFactor
    ) {
        /** 冷启动健康默认遥测视图。 */
        public static final TelemetryView HEALTHY_EMPTY = new TelemetryView(0.0D, 0.0D, 0L, 1.0D, 0L, 1.0D);
    }

    private record LocalSnapshot(double ewmaTtftMs, double ewmaE2eMs, long samples, double successRate,
                                 long cooldownUntilMs, long lastCooldownEndMs) {
    }

    private record RemoteSnapshot(double ewmaTtftMs, double ewmaE2eMs, long samples, double successRate,
                                  long cooldownUntilMs, long lastCooldownEndMs, long updatedAtMs, long fetchedAtMs) {
    }

    private static final class LocalState {
        private long windowStartedAt;
        private double ewmaTtftMs;
        private double ewmaE2eMs;
        private long successCount;
        private long failureCount;
        private int consecutiveServerErrors;
        private long cooldownUntilMs;
        private long lastCooldownEndMs;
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
            consecutiveServerErrors = 0;
            dirty = true;
        }

        private synchronized void recordCooldownFailure(long now, long cooldownMs,
                                                        LlmRoutingProperties.Telemetry cfg) {
            rotateIfExpired(now, cfg);
            failureCount++;
            long target = now + Math.max(1_000L, cooldownMs);
            if (target > cooldownUntilMs) {
                cooldownUntilMs = target;
                lastCooldownEndMs = target;
            }
            dirty = true;
        }

        private synchronized void recordServerFailure(long now, LlmRoutingProperties.Telemetry cfg) {
            rotateIfExpired(now, cfg);
            failureCount++;
            consecutiveServerErrors++;
            if (consecutiveServerErrors >= Math.max(1, cfg.getConsecutiveServerErrorThreshold())) {
                long target = now + Math.max(1_000L, cfg.getServerErrorCooldownSeconds() * 1_000L);
                if (target > cooldownUntilMs) {
                    cooldownUntilMs = target;
                    lastCooldownEndMs = target;
                }
            }
            dirty = true;
        }

        private synchronized LocalSnapshot snapshot(long now, LlmRoutingProperties.Telemetry cfg) {
            rotateIfExpired(now, cfg);
            long total = successCount + failureCount;
            double rate = total == 0L ? 1.0D : (double) successCount / (double) total;
            return new LocalSnapshot(ewmaTtftMs, ewmaE2eMs, successCount, rate, cooldownUntilMs, lastCooldownEndMs);
        }

        private boolean isDirty() {
            return dirty;
        }

        private synchronized LocalSnapshot consumeDirtySnapshot(long now, LlmRoutingProperties.Telemetry cfg) {
            if (!dirty) {
                return null;
            }
            dirty = false;
            return snapshot(now, cfg);
        }

        private void rotateIfExpired(long now, LlmRoutingProperties.Telemetry cfg) {
            long windowMs = Math.max(60L, cfg.getWindowSeconds()) * 1_000L;
            if (now - windowStartedAt >= windowMs) {
                // 保留折半历史样本实现平滑窗口过渡，防止整点瞬时清零抖动
                successCount = successCount / 2L;
                failureCount = failureCount / 2L;
                windowStartedAt = now;
            }
        }
    }
}
