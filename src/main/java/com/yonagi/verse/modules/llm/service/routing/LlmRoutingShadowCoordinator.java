package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.config.SchedulingConfig;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRoutePolicyMapper;
import com.yonagi.verse.modules.llm.infra.routing.LlmRoutingShadowStatsStore;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 智能路由影子模式（Shadow Mode）异步协调器。
 *
 * <p>严格资源隔离保证：</p>
 * <ul>
 *     <li>固定模型热路径仅执行纯内存 {@code Set.contains} 与权益布尔检查，零同步 DB/Redis IO；</li>
 *     <li>仅在独立有界线程池（默认 1~2 线程，队列 128，满载直接丢弃）中按采样率运行 {@code shadowReadOnly=true} 评估；</li>
 *     <li>影子执行严禁写会话粘性、跳过实时 DB 可用性与预算 SQL，统计结果通过单 Key 原子 Lua 写入 Redis 日桶，零 DB 写竞争。</li>
 * </ul>
 */
@Slf4j
@Component
public class LlmRoutingShadowCoordinator {

    private final LlmRoutingProperties properties;
    private final LlmRoutePolicyMapper policyMapper;
    private final SmartModelRouter smartModelRouter;
    private final ThreadPoolExecutor shadowExecutor;
    private volatile Set<Long> shadowEnabledTenantIds = Set.of();
    private volatile MeterRegistry meterRegistry;
    private volatile LlmRoutingShadowStatsStore shadowStatsStore;

    @Autowired
    public LlmRoutingShadowCoordinator(LlmRoutingProperties properties,
                                       LlmRoutePolicyMapper policyMapper,
                                       SmartModelRouter smartModelRouter) {
        this.properties = properties;
        this.policyMapper = policyMapper;
        this.smartModelRouter = smartModelRouter;
        LlmRoutingProperties.Shadow cfg = properties.getShadow();
        int core = Math.max(1, cfg.getCorePoolSize());
        int max = Math.max(core, cfg.getMaxPoolSize());
        int queueSize = Math.max(16, cfg.getQueueCapacity());
        AtomicInteger threadSeq = new AtomicInteger(1);
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "verse-route-shadow-" + threadSeq.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
        this.shadowExecutor = new ThreadPoolExecutor(
                core, max, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueSize),
                factory,
                (runnable, executor) -> recordDropped());
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @Autowired(required = false)
    public void setShadowStatsStore(LlmRoutingShadowStatsStore shadowStatsStore) {
        this.shadowStatsStore = shadowStatsStore;
    }

    /**
     * 后台定时刷新开启影子模式的租户集合（走覆盖索引，单次有界上限 500）。
     */
    @Scheduled(fixedDelayString = "${verse.llm.routing.shadow.tenant-refresh-delay-ms:10000}",
            scheduler = SchedulingConfig.RELAY_SCHEDULER)
    public void refreshShadowTenants() {
        if (!properties.isEnabled()) {
            shadowEnabledTenantIds = Set.of();
            return;
        }
        try {
            int limit = Math.max(1, properties.getShadow().getMaxTrackedTenants());
            List<Long> ids = policyMapper.selectShadowEnabledTenantIds(limit);
            shadowEnabledTenantIds = ids == null || ids.isEmpty() ? Set.of() : Set.copyOf(ids);
        } catch (RuntimeException e) {
            log.debug("[llm-routing-shadow] 刷新影子租户集合失败，沿用上次内存快照", e);
        }
    }

    /**
     * 租户更新路由策略提交后立即更新本机内存租户集，避免等待 10 秒轮询窗口。
     */
    public void updateLocalTenantState(Long tenantId, boolean shadowActive) {
        if (tenantId == null) {
            return;
        }
        Set<Long> next = new HashSet<>(shadowEnabledTenantIds);
        if (shadowActive) {
            next.add(tenantId);
        } else {
            next.remove(tenantId);
        }
        shadowEnabledTenantIds = Set.copyOf(next);
    }

    /**
     * 兼容既有 7 参签名入口（未传 {@code actualServiceId} 时仅执行对比日志，不计入服务对迁移）。
     */
    public void maybeSubmitShadow(UserContext ctx,
                                  TenantSnapshot tenant,
                                  ModelOperation operation,
                                  String body,
                                  String actualModelAlias,
                                  String requestId,
                                  Instant requestStartedAt) {
        maybeSubmitShadow(ctx, tenant, operation, body, null, actualModelAlias, requestId, requestStartedAt);
    }

    /**
     * 对固定模型成功请求按采样率异步提交影子对比评估并原子累加至 Redis 日桶（零同步 IO、零主链路副作用）。
     */
    public void maybeSubmitShadow(UserContext ctx,
                                  TenantSnapshot tenant,
                                  ModelOperation operation,
                                  String body,
                                  Long actualServiceId,
                                  String actualModelAlias,
                                  String requestId,
                                  Instant requestStartedAt) {
        if (tenant == null || !properties.isEnabled()
                || !tenant.entitlement().smartRoutingEnabled()
                || (operation != ModelOperation.CHAT_COMPLETIONS && operation != ModelOperation.RESPONSES)
                || !shadowEnabledTenantIds.contains(tenant.tenantId())) {
            return;
        }
        double sampleRate = properties.getShadow().getSampleRate();
        if (sampleRate <= 0.0D || (sampleRate < 1.0D && ThreadLocalRandom.current().nextDouble() >= sampleRate)) {
            return;
        }
        // 复制不可变身份上下文快照，严禁异步线程依赖请求线程 ThreadLocal。
        UserContext snapshotCtx = ctx == null ? null : new UserContext()
                .setUserId(ctx.getUserId())
                .setCurrentTenantId(ctx.getCurrentTenantId())
                .setApiKeyId(ctx.getApiKeyId());
        shadowExecutor.execute(() -> runShadowEvaluation(
                snapshotCtx, tenant, operation, body, actualServiceId, actualModelAlias, requestId, requestStartedAt));
    }

    private void runShadowEvaluation(UserContext ctx,
                                     TenantSnapshot tenant,
                                     ModelOperation operation,
                                     String body,
                                     Long actualServiceId,
                                     String actualModelAlias,
                                     String requestId,
                                     Instant requestStartedAt) {
        try {
            SmartModelRouter.ShadowComparisonOutcome comparison = smartModelRouter.evaluateShadowComparison(
                    ctx, tenant, operation, body, actualServiceId, requestStartedAt);
            RoutingPlan shadowPlan = comparison.shadowPlan();
            var shadowService = shadowPlan.candidates().getFirst().service();
            String shadowModel = shadowService.getName();
            LlmRoutingShadowStatsStore store = this.shadowStatsStore;
            // 仅传入明确 actualServiceId 时写入分歧统计，避免 7 参兼容重载将未知模型误计为分歧样本。
            if (store != null && actualServiceId != null) {
                store.recordSample(
                        tenant.tenantId(),
                        requestStartedAt,
                        actualServiceId,
                        shadowService.getServiceId(),
                        shadowPlan.assessment().tier().name(),
                        shadowPlan.routeLatencyMs(),
                        comparison.actualEstimatedCostFen(),
                        comparison.shadowEstimatedCostFen());
            }
            log.info("[llm-routing-shadow] requestId={}, tenantId={}, actualModel={}, shadowModel={}, "
                            + "strategy={}, complexity={}, routeLatencyMs={}",
                    requestId, tenant.tenantId(), actualModelAlias, shadowModel,
                    shadowPlan.effectiveStrategy(), shadowPlan.assessment().tier(), shadowPlan.routeLatencyMs());
        } catch (RuntimeException ignored) {
            // 影子旁路异常静默降级，绝不影响业务与告警噪声。
            log.debug("[llm-routing-shadow] 影子模拟跳过: requestId={}, tenantId={}, reason={}",
                    requestId, tenant.tenantId(), ignored.getMessage());
        }
    }

    private void recordDropped() {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.shadow.dropped").increment();
        }
    }

    @PreDestroy
    public void shutdown() {
        shadowExecutor.shutdownNow();
    }
}
