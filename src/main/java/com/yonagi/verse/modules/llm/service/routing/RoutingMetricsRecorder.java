package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 智能模型路由统一监控指标记录器。
 *
 * <p>集中维护智能路由全部 8 项 Micrometer 指标名与固定标签契约，
 * 避免多组件分散埋点导致的标签数不一致（Prometheus 注册冲突）与命名漂移。</p>
 */
@Component
public class RoutingMetricsRecorder {

    private volatile MeterRegistry meterRegistry;

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /** 记录路由决策耗时与结果计数。 */
    public void recordDecision(String outcome, String strategy, String complexity,
                               boolean shadow, long startNanos) {
        MeterRegistry registry = this.meterRegistry;
        if (registry == null) {
            return;
        }
        String mode = shadow ? "shadow" : "live";
        registry.timer("verse.llm.routing.decision.latency",
                "strategy", strategy, "complexity", complexity, "mode", mode)
                .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
        registry.counter("verse.llm.routing.decisions",
                "strategy", strategy, "complexity", complexity, "outcome", outcome).increment();
    }

    /** 记录会话粘性命中/未命中/迁出/非法跳过结果（STATIC 与 DYNAMIC 统一双标签）。 */
    public void recordStickiness(String source, String result) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null && source != null && result != null) {
            registry.counter("verse.llm.routing.stickiness", "source", source, "result", result).increment();
        }
    }

    /** 记录软粘性主动迁出的终态成败指标。 */
    public void recordMigration(String source, String reason, String outcome) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null && source != null && reason != null && outcome != null) {
            registry.counter("verse.llm.routing.stickiness.migration",
                    "source", source, "reason", reason, "outcome", outcome).increment();
        }
    }

    /** 记录 v2 软粘性锚点原子写/墓碑失效结果。 */
    public void recordAnchorWrite(String source, String outcome) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null && source != null && outcome != null) {
            registry.counter("verse.llm.routing.stickiness.anchor.writes",
                    "source", source, "outcome", outcome).increment();
        }
    }

    /** 记录 Responses API 响应链强绑定查找与写入结果。 */
    public void recordResponsesBinding(String action, String outcome) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null && action != null && outcome != null) {
            registry.counter("verse.llm.routing.responses.binding",
                    "action", action, "outcome", outcome).increment();
        }
    }

    /** 记录弱依赖 Redis 组件降级次数。 */
    public void recordRedisDegraded(String component) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.redis.degraded", "component", component).increment();
        }
    }

    /** 汇总智能路由真实 Prompt Cache 输入与命中 Token 指标。 */
    public void recordCacheTokenTelemetry(boolean actualStickyHit, UsageBreakdown usage) {
        MeterRegistry registry = this.meterRegistry;
        if (registry == null || usage == null || !usage.valid()
                || usage.inputTokens() == null || usage.inputTokens() <= 0L) {
            return;
        }
        String stickyTag = String.valueOf(actualStickyHit);
        registry.counter("verse.llm.routing.cache.input.tokens", "sticky_hit", stickyTag)
                .increment(usage.inputTokens());
        if (usage.cachedInputTokens() != null && usage.cachedInputTokens() > 0L) {
            registry.counter("verse.llm.routing.cache.hit.tokens", "sticky_hit", stickyTag)
                    .increment(usage.cachedInputTokens());
        }
    }
}
