package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.LlmPlanPolicy;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.domain.routing.CandidateRuntimeSnapshot;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.routing.ModelRuntimeMetricsTracker;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 智能路由候选池与实时运行态快照统一装配器。
 *
 * <p>作为静态候选池与 5 类实时运行态信号（实时可调用状态、分时定价、限流余量、无锁预算提示、熔断与遥测）的唯一权威汇聚点，
 * 供多候选评估流水线、Responses 强绑定快路径及 OpenAI {@code /models} 别名暴露共用。</p>
 */
@Component
@RequiredArgsConstructor
public class RouteCandidateSnapshotLoader {

    private final RouteCandidateCacheReader cacheReader;
    private final LlmServiceMapper serviceMapper;
    private final PricingResolver pricingResolver;
    private final RateLimiter rateLimiter;
    private final InvocationBudgetPort budgetPort;
    private final CircuitBreaker circuitBreaker;
    private final ModelRuntimeMetricsTracker metricsTracker;
    private final RoutingMetricsRecorder metricsRecorder;

    /**
     * 批量加载多候选池的静态描述符、缓存条目与实时运行态快照。
     *
     * @param tenant            当前活跃租户快照
     * @param explicitMemberIds 自定义路由组显式成员 ID 集合（默认 {@code auto} 组传 {@code null}）
     * @param requestStartedAt  请求发起时间（用于分时定价计算）
     * @param shadowReadOnly    是否为影子只读模式（{@code true} 时跳过实时 DB 可用性、限流水位与预算查询）
     * @return 不可变池快照（无候选时返回空快照）
     */
    public PoolSnapshot loadPoolSnapshot(TenantSnapshot tenant,
                                         Set<Long> explicitMemberIds,
                                         Instant requestStartedAt,
                                         boolean shadowReadOnly) {
        RouteCandidateCacheReader.CachedCandidatePool pool = cacheReader.loadCandidatePool(tenant.tenantId());
        if (pool == null || pool.entries() == null || pool.entries().isEmpty()) {
            return PoolSnapshot.empty();
        }
        boolean isCustomPool = explicitMemberIds != null;
        if (isCustomPool && explicitMemberIds.isEmpty()) {
            return PoolSnapshot.empty();
        }

        Set<Long> callableIds = shadowReadOnly ? null : new HashSet<>(safeCallableIds(tenant.tenantId()));
        List<RouteCandidateDescriptor> descriptors = new ArrayList<>(pool.entries().size());
        Map<Long, RouteCandidateCacheReader.CachedCandidateEntry> entryById = new HashMap<>(pool.entries().size());
        List<Long> candidateIds = new ArrayList<>(pool.entries().size());

        for (RouteCandidateCacheReader.CachedCandidateEntry entry : pool.entries()) {
            if (entry.service() == null || entry.service().getServiceId() == null) {
                continue;
            }
            Long sid = entry.service().getServiceId();
            if (isCustomPool && !explicitMemberIds.contains(sid)) {
                continue;
            }
            if (callableIds != null && !callableIds.contains(sid)) {
                continue;
            }
            descriptors.add(entry.toDescriptor());
            entryById.put(sid, entry);
            candidateIds.add(sid);
        }
        if (descriptors.isEmpty()) {
            return PoolSnapshot.empty();
        }

        // 批量加载实时分时定价（1 次租户级缓存读）、限流水位（1 次 MGET）、遥测快照（1 次 Pipeline）与无锁预算提示
        Map<Long, PricingSnapshot> pricingByService = pricingResolver.resolveBatch(
                tenant.tenantId(), candidateIds, requestStartedAt);
        Map<Long, RateLimiter.ModelRateUsage> rateUsageByService = shadowReadOnly
                ? Map.of() : peekRateSafely(candidateIds);
        Set<Long> unavailableBudgetIds = shadowReadOnly
                ? Set.of() : budgetPort.findKnownUnavailableOrExhaustedModelIds(tenant.tenantId(), candidateIds);
        Map<Long, ModelRuntimeMetricsTracker.TelemetryView> telemetryByService =
                metricsTracker.snapshotBatch(candidateIds);

        TenantPlanEntitlement entitlement = tenant.entitlement();
        Map<Long, CandidateRuntimeSnapshot> runtimeByService = new HashMap<>(descriptors.size());
        for (RouteCandidateDescriptor desc : descriptors) {
            Long sid = desc.serviceId();
            runtimeByService.put(sid, buildRuntimeSnapshot(
                    desc,
                    entitlement,
                    telemetryByService.getOrDefault(sid, ModelRuntimeMetricsTracker.TelemetryView.HEALTHY_EMPTY),
                    rateUsageByService.get(sid),
                    unavailableBudgetIds.contains(sid),
                    pricingByService.getOrDefault(sid, PricingSnapshot.unpriced())));
        }
        return new PoolSnapshot(List.copyOf(descriptors), Map.copyOf(entryById), Map.copyOf(runtimeByService));
    }

    /**
     * 在租户静态池与实时可调用集合中定位单个指定服务条目（供 Responses 强绑定前置核验，未命中时不触发额外定价/遥测 IO）。
     */
    public Optional<RouteCandidateCacheReader.CachedCandidateEntry> findCallableEntry(Long tenantId, long serviceId) {
        RouteCandidateCacheReader.CachedCandidatePool pool = cacheReader.loadCandidatePool(tenantId);
        RouteCandidateCacheReader.CachedCandidateEntry boundEntry = null;
        if (pool != null && pool.entries() != null) {
            for (RouteCandidateCacheReader.CachedCandidateEntry entry : pool.entries()) {
                if (entry != null && entry.service() != null
                        && Long.valueOf(serviceId).equals(entry.service().getServiceId())) {
                    boundEntry = entry;
                    break;
                }
            }
        }
        Set<Long> callableIds = new HashSet<>(safeCallableIds(tenantId));
        if (boundEntry == null || !callableIds.contains(serviceId)) {
            return Optional.empty();
        }
        return Optional.of(boundEntry);
    }

    /**
     * 为单个已定位的候选加载实时运行态快照（强绑定路径通过 {@code includeSoftBudgetHint=false} 跳过无锁软预算提示）。
     */
    public CandidateRuntimeSnapshot loadSingleRuntimeSnapshot(TenantSnapshot tenant,
                                                              RouteCandidateDescriptor desc,
                                                              Instant requestStartedAt,
                                                              boolean includeSoftBudgetHint) {
        Long sid = desc.serviceId();
        List<Long> singleId = List.of(sid);
        Map<Long, PricingSnapshot> pricingMap = pricingResolver.resolveBatch(
                tenant.tenantId(), singleId, requestStartedAt);
        Map<Long, RateLimiter.ModelRateUsage> rateMap = peekRateSafely(singleId);
        boolean budgetUnavailable = includeSoftBudgetHint
                && budgetPort.findKnownUnavailableOrExhaustedModelIds(tenant.tenantId(), singleId).contains(sid);
        Map<Long, ModelRuntimeMetricsTracker.TelemetryView> telemetryMap = metricsTracker.snapshotBatch(singleId);

        ModelRuntimeMetricsTracker.TelemetryView telemetry = telemetryMap.getOrDefault(
                sid, ModelRuntimeMetricsTracker.TelemetryView.HEALTHY_EMPTY);
        return buildRuntimeSnapshot(
                desc,
                tenant.entitlement(),
                telemetry,
                rateMap.get(sid),
                budgetUnavailable,
                pricingMap.getOrDefault(sid, PricingSnapshot.unpriced()));
    }

    /**
     * 计算租户当前实时可调用且至少支持一个允许文本协议（Chat / Responses）的服务 ID 摘要。
     */
    public RoutableTextSummary resolveRoutableTextSummary(Long tenantId, TenantPlanEntitlement entitlement) {
        RouteCandidateCacheReader.CachedCandidatePool pool = cacheReader.loadCandidatePool(tenantId);
        if (pool == null || pool.entries() == null || pool.entries().isEmpty()) {
            return RoutableTextSummary.EMPTY;
        }
        Set<Long> callableIds = new HashSet<>(safeCallableIds(tenantId));
        if (callableIds.isEmpty()) {
            return RoutableTextSummary.EMPTY;
        }
        Set<Long> routableServiceIds = new HashSet<>();
        boolean defaultPoolHasRoutable = false;
        for (RouteCandidateCacheReader.CachedCandidateEntry entry : pool.entries()) {
            if (entry.service() == null || !callableIds.contains(entry.service().getServiceId())) {
                continue;
            }
            RouteCandidateDescriptor desc = entry.toDescriptor();
            if (hasAllowedTextProtocol(desc, entitlement)) {
                routableServiceIds.add(desc.serviceId());
                if (entry.participateInAuto()) {
                    defaultPoolHasRoutable = true;
                }
            }
        }
        if (routableServiceIds.isEmpty()) {
            return RoutableTextSummary.EMPTY;
        }
        return new RoutableTextSummary(Set.copyOf(routableServiceIds), defaultPoolHasRoutable);
    }

    /** 解析单个模型在指定时刻的实时分时定价快照（无定价时返回 {@link PricingSnapshot#unpriced()}）。 */
    public PricingSnapshot resolvePricingSnapshot(Long tenantId, Long serviceId, Instant requestStartedAt) {
        Map<Long, PricingSnapshot> pricingMap = pricingResolver.resolveBatch(
                tenantId, List.of(serviceId), requestStartedAt);
        return pricingMap.getOrDefault(serviceId, PricingSnapshot.unpriced());
    }

    private CandidateRuntimeSnapshot buildRuntimeSnapshot(RouteCandidateDescriptor desc,
                                                          TenantPlanEntitlement entitlement,
                                                          ModelRuntimeMetricsTracker.TelemetryView telemetry,
                                                          RateLimiter.ModelRateUsage rateUsage,
                                                          boolean budgetUnavailable,
                                                          PricingSnapshot pricing) {
        Long sid = desc.serviceId();
        boolean cbOpen = circuitBreaker.isOpen(String.valueOf(sid));
        RateHeadroom headroom = computeRateHeadroom(desc, entitlement, rateUsage);
        return new CandidateRuntimeSnapshot(
                sid,
                cbOpen,
                telemetry.cooldownRemainingMs(),
                telemetry.ewmaTtftMs(),
                telemetry.ewmaE2eMs(),
                telemetry.samples(),
                telemetry.successRate(),
                headroom.ratio(),
                telemetry.recoveryRampFactor(),
                headroom.saturated(),
                budgetUnavailable,
                pricing,
                telemetry.ttftSamples(),
                telemetry.cooldownReason());
    }

    private boolean hasAllowedTextProtocol(RouteCandidateDescriptor desc, TenantPlanEntitlement entitlement) {
        UpstreamProtocol chatProto = desc.protocolFor(ModelOperation.CHAT_COMPLETIONS);
        if (chatProto != null && LlmPlanPolicy.isProtocolAllowed(entitlement, chatProto)) {
            return true;
        }
        UpstreamProtocol respProto = desc.protocolFor(ModelOperation.RESPONSES);
        return respProto != null && LlmPlanPolicy.isProtocolAllowed(entitlement, respProto);
    }

    private Map<Long, RateLimiter.ModelRateUsage> peekRateSafely(List<Long> candidateIds) {
        try {
            return rateLimiter.peekModelUsage(candidateIds);
        } catch (RuntimeException e) {
            metricsRecorder.recordRedisDegraded("rate_peek");
            return Map.of();
        }
    }

    private RateHeadroom computeRateHeadroom(RouteCandidateDescriptor desc,
                                             TenantPlanEntitlement entitlement,
                                             RateLimiter.ModelRateUsage usage) {
        if (!entitlement.modelRateLimitEnabled() || usage == null) {
            return new RateHeadroom(1.0D, false);
        }
        double ratio = 1.0D;
        boolean saturated = false;
        if (desc.rateLimitRpm() != null && desc.rateLimitRpm() > 0) {
            int cap = Math.min(desc.rateLimitRpm(), entitlement.maxRpm());
            if (usage.currentRpm() >= cap) {
                saturated = true;
                ratio = 0.0D;
            } else {
                ratio = Math.min(ratio, Math.max(0.0D, (double) (cap - usage.currentRpm()) / (double) cap));
            }
        }
        if (desc.rateLimitTpm() != null && desc.rateLimitTpm() > 0) {
            int cap = Math.min(desc.rateLimitTpm(), entitlement.maxTpm());
            if (usage.currentTpm() >= cap) {
                saturated = true;
                ratio = 0.0D;
            } else {
                ratio = Math.min(ratio, Math.max(0.0D, (double) (cap - usage.currentTpm()) / (double) cap));
            }
        }
        return new RateHeadroom(ratio, saturated);
    }

    private List<Long> safeCallableIds(Long tenantId) {
        List<Long> ids = serviceMapper.selectCallableServiceIds(tenantId);
        return ids == null ? List.of() : ids;
    }

    private record RateHeadroom(double ratio, boolean saturated) {
    }

    /** 多候选静态池与实时运行态聚合快照。 */
    public record PoolSnapshot(
            /** 过滤后的静态候选描述符列表。 */
            List<RouteCandidateDescriptor> descriptors,
            /** 按服务 ID 索引的原始缓存条目映射（保留密文凭证实体供后续构建执行计划）。 */
            Map<Long, RouteCandidateCacheReader.CachedCandidateEntry> entryById,
            /** 按服务 ID 索引的实时运行态快照映射。 */
            Map<Long, CandidateRuntimeSnapshot> runtimeByService
    ) {
        private static final PoolSnapshot EMPTY = new PoolSnapshot(List.of(), Map.of(), Map.of());

        /** 返回空候选池快照。 */
        public static PoolSnapshot empty() {
            return EMPTY;
        }

        /** 判断池内是否无任何可用候选。 */
        public boolean isEmpty() {
            return descriptors == null || descriptors.isEmpty();
        }
    }

    /** 租户内具备允许文本路由协议的实时可调用服务摘要（供 OpenAI {@code /models} 别名动态拼接）。 */
    public record RoutableTextSummary(
            /** 全部实时可调用且协议合规的服务 ID 集合。 */
            Set<Long> routableServiceIds,
            /** 默认 {@code auto} 候选池（{@code participateInAuto=true}）是否存在至少一个可路由模型。 */
            boolean defaultPoolHasRoutable
    ) {
        /** 空摘要常量。 */
        public static final RoutableTextSummary EMPTY = new RoutableTextSummary(Set.of(), false);

        /** 判断是否无任何可路由模型。 */
        public boolean isEmpty() {
            return routableServiceIds == null || routableServiceIds.isEmpty();
        }
    }
}
