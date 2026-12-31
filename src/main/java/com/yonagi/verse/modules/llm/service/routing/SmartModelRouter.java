package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.PlaygroundModelParameterPolicy;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.LlmPlanPolicy;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.domain.routing.CandidateRuntimeSnapshot;
import com.yonagi.verse.modules.llm.domain.routing.ClassificationInvocationMode;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityClassifier;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestFeatureExtractor;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.RouteWeights;
import com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.routing.ModelRuntimeMetricsTracker;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Verse 智能模型路由核心引擎（五阶段路由漏斗编排）。
 *
 * <p>编排流程：入口门控与别名解析 → 租户策略与候选静态池缓存 + 批量实时可用性复核 → 双协议特征提取与复杂度分级
 * → 硬约束过滤 → 批量活跃分时定价/实时遥测/软限流/无锁预算提示汇总 → 质量门槛与多目标排序输出不可变 {@link RoutingPlan}。</p>
 */
@Slf4j
@Service
public class SmartModelRouter {

    private static final int STICKINESS_BREAK_TIER_DELTA = 2;

    private final LlmRoutingProperties properties;
    private final RouteCandidateCacheReader cacheReader;
    private final LlmServiceMapper serviceMapper;
    private final RequestFeatureExtractor featureExtractor;
    private final ComplexityClassifier complexityClassifier;
    private final HardConstraintFilter hardConstraintFilter;
    private final ModelCapabilityProfileResolver profileResolver;
    private final MultiObjectiveRouteScorer scorer;
    private final PricingResolver pricingResolver;
    private final CircuitBreaker circuitBreaker;
    private final RateLimiter rateLimiter;
    private final InvocationBudgetPort budgetPort;
    private final ModelRuntimeMetricsTracker metricsTracker;
    private final StringRedisTemplate stringRedisTemplate;
    private volatile MeterRegistry meterRegistry;

    @Autowired
    public SmartModelRouter(LlmRoutingProperties properties,
                            RouteCandidateCacheReader cacheReader,
                            LlmServiceMapper serviceMapper,
                            RequestFeatureExtractor featureExtractor,
                            ComplexityClassifier complexityClassifier,
                            HardConstraintFilter hardConstraintFilter,
                            ModelCapabilityProfileResolver profileResolver,
                            MultiObjectiveRouteScorer scorer,
                            PricingResolver pricingResolver,
                            CircuitBreaker circuitBreaker,
                            RateLimiter rateLimiter,
                            InvocationBudgetPort budgetPort,
                            ModelRuntimeMetricsTracker metricsTracker,
                            @Autowired(required = false) StringRedisTemplate stringRedisTemplate) {
        this.properties = properties;
        this.cacheReader = cacheReader;
        this.serviceMapper = serviceMapper;
        this.featureExtractor = featureExtractor;
        this.complexityClassifier = complexityClassifier;
        this.hardConstraintFilter = hardConstraintFilter;
        this.profileResolver = profileResolver;
        this.scorer = scorer;
        this.pricingResolver = pricingResolver;
        this.circuitBreaker = circuitBreaker;
        this.rateLimiter = rateLimiter;
        this.budgetPort = budgetPort;
        this.metricsTracker = metricsTracker;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * 快速无状态预校验（用于非流式请求进入 {@code InFlightRequestCoalescer} 前的 {@code preflight}，不执行选路或查库预算）。
     */
    public void preflightAutoRequest(TenantSnapshot tenant,
                                     ModelOperation operation,
                                     String body,
                                     String rawModel,
                                     RouteRequestOptions options) {
        requireSupportedOperation(operation);
        requireGlobalEnabled();
        requirePlanEntitled(tenant);
        RouteAliasResolver.resolve(rawModel, options);
        featureExtractor.validateAndExtractRequestedMaxOutput(body, operation);
    }

    /**
     * 执行完整五阶段智能路由，产出不可变有序执行计划 {@link RoutingPlan}。
     *
     * @param ctx              当前认证上下文
     * @param tenant           已核验的活跃租户快照
     * @param operation        客户端操作（仅支持 CHAT_COMPLETIONS / RESPONSES）
     * @param body             原始请求 JSON
     * @param rawModel         原始请求模型别名
     * @param options          可选路由请求头
     * @param requestStartedAt 请求发起时间
     * @param shadowReadOnly   是否为影子只读模式（true 时跳过实时 DB 可用性与预算查询，且严禁写粘性）
     * @return 不可变路由执行计划
     */
    public RoutingPlan plan(UserContext ctx,
                            TenantSnapshot tenant,
                            ModelOperation operation,
                            String body,
                            String rawModel,
                            RouteRequestOptions options,
                            Instant requestStartedAt,
                            boolean shadowReadOnly) {
        long startNanos = System.nanoTime();
        requireSupportedOperation(operation);
        requireGlobalEnabled();
        requirePlanEntitled(tenant);
        RouteAliasResolver.ResolvedRouteRequest resolved = RouteAliasResolver.resolve(rawModel, options);
        RoutePolicyConfig policy = resolvePolicy(tenant.tenantId());
        if (!policy.enabled()) {
            recordDecision("disabled", policy.defaultStrategy().name(), "NONE", shadowReadOnly, startNanos);
            throw new ClientException(LlmForwardErrorCodeEnum.SMART_ROUTING_DISABLED);
        }

        RequestProfile requestProfile = featureExtractor.extract(body, operation);
        ComplexityAssessment assessment = classifySafely(
                requestProfile, shadowReadOnly ? ClassificationInvocationMode.TENANT_SHADOW : ClassificationInvocationMode.LIVE);
        boolean strategyOverridden = resolved.explicitStrategy() != null;
        RouteStrategy effectiveStrategy = strategyOverridden ? resolved.explicitStrategy() : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, strategyOverridden);

        StickyChoice sticky = (!shadowReadOnly && policy.sessionStickinessEnabled()
                && resolved.sessionId() != null && ctx != null && ctx.getApiKeyId() != null)
                ? lookupStickiness(tenant.tenantId(), ctx.getApiKeyId(), resolved.sessionId(), assessment.tier())
                : StickyChoice.NONE;

        EvaluationContext eval = evaluatePool(
                tenant, requestProfile, assessment, policy, effectiveWeights,
                sticky.serviceId(), requestStartedAt, shadowReadOnly, false);

        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (eval.candidates().isEmpty()) {
            recordDecision("no_candidate", effectiveStrategy.name(), assessment.tier().name(), shadowReadOnly, startNanos);
            if (!eval.filterOutcome().runtimeDegraded().isEmpty()) {
                throw new ClientException("当前租户符合条件的模型均暂不可用（熔断、冷却、限流或预算已达上限），请稍后重试",
                        LlmForwardErrorCodeEnum.ROUTER_FAILED);
            }
            throw new ClientException("当前租户没有满足请求能力、协议或上下文要求的可用模型",
                    LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }

        boolean stickyHit = sticky.serviceId() != null
                && sticky.serviceId().equals(eval.candidates().getFirst().service().getServiceId());
        if (!shadowReadOnly && resolved.sessionId() != null && policy.sessionStickinessEnabled()) {
            String stickyOutcome = sticky.brokenByEscalation() ? "broken_escalation"
                    : sticky.serviceId() == null ? "miss"
                    : stickyHit ? "hit" : "broken_unavailable";
            recordStickinessMetric(stickyOutcome);
        }
        recordDecision("success", effectiveStrategy.name(), assessment.tier().name(), shadowReadOnly, startNanos);

        return new RoutingPlan(
                resolved.normalizedAlias(),
                effectiveStrategy,
                effectiveWeights,
                assessment,
                requestProfile,
                policy,
                eval.candidates(),
                eval.filterOutcome().rejected(),
                latencyMs,
                resolved.sessionId(),
                stickyHit);
    }

    /**
     * 只读 Dry-Run 模拟评估（绝不调用上游、不扣限流/预算、不写粘性，候选为空也不抛错而返回完整诊断视图）。
     */
    public SimulationOutcome simulate(TenantSnapshot tenant,
                                      ModelOperation operation,
                                      String body,
                                      RouteStrategy overrideStrategy,
                                      Instant requestStartedAt) {
        long startNanos = System.nanoTime();
        requireSupportedOperation(operation);
        requirePlanEntitled(tenant);
        RoutePolicyConfig policy = resolvePolicy(tenant.tenantId());
        RequestProfile requestProfile = featureExtractor.extract(body, operation);
        ComplexityAssessment assessment = classifySafely(requestProfile, ClassificationInvocationMode.DRY_RUN);
        boolean overridden = overrideStrategy != null;
        RouteStrategy effectiveStrategy = overridden ? overrideStrategy : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, overridden);

        EvaluationContext eval = evaluatePool(
                tenant, requestProfile, assessment, policy, effectiveWeights,
                null, requestStartedAt, false, false);
        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        return new SimulationOutcome(
                policy, effectiveStrategy, effectiveWeights, requestProfile, assessment,
                eval.candidates(), eval.filterOutcome().rejected(), latencyMs);
    }

    /**
     * 执行 PlayGround 工作台专用路由规划（跳过普通 API {@code max_output_tokens} 硬过滤，由工作台独立参数策略校验；
     * 默认不绑定多轮会话粘性，确保每轮直观展现动态选路）。
     */
    public RoutingPlan planForPlayground(UserContext ctx,
                                         TenantSnapshot tenant,
                                         String body,
                                         String rawModel,
                                         Instant requestStartedAt) {
        long startNanos = System.nanoTime();
        requireGlobalEnabled();
        requirePlanEntitled(tenant);
        RouteAliasResolver.ResolvedRouteRequest resolved = RouteAliasResolver.resolve(rawModel, RouteRequestOptions.EMPTY);
        RoutePolicyConfig policy = resolvePolicy(tenant.tenantId());
        if (!policy.enabled()) {
            recordDecision("disabled", policy.defaultStrategy().name(), "NONE", false, startNanos);
            throw new ClientException(LlmForwardErrorCodeEnum.SMART_ROUTING_DISABLED);
        }

        RequestProfile requestProfile = featureExtractor.extract(body, ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment assessment = classifySafely(requestProfile, ClassificationInvocationMode.LIVE);
        boolean strategyOverridden = resolved.explicitStrategy() != null;
        RouteStrategy effectiveStrategy = strategyOverridden ? resolved.explicitStrategy() : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, strategyOverridden);

        EvaluationContext eval = evaluatePool(
                tenant, requestProfile, assessment, policy, effectiveWeights,
                null, requestStartedAt, false, true);

        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (eval.candidates().isEmpty()) {
            recordDecision("no_candidate", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
            if (!eval.filterOutcome().runtimeDegraded().isEmpty()) {
                throw new ClientException("当前租户符合条件的模型均暂不可用（熔断、冷却、限流或预算已达上限），请稍后重试",
                        LlmForwardErrorCodeEnum.ROUTER_FAILED);
            }
            boolean rejectedByContext = eval.filterOutcome().rejected().stream()
                    .anyMatch(item -> HardConstraintFilter.REASON_CONTEXT_WINDOW_INSUFFICIENT.equals(item.reason()));
            if (rejectedByContext) {
                throw PlaygroundModelParameterPolicy.contextLimitException();
            }
            throw new ClientException("当前租户没有满足请求能力、协议或上下文要求的可用模型",
                    LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }
        recordDecision("success", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
        return new RoutingPlan(
                resolved.normalizedAlias(),
                effectiveStrategy,
                effectiveWeights,
                assessment,
                requestProfile,
                policy,
                eval.candidates(),
                eval.filterOutcome().rejected(),
                latencyMs,
                null,
                false);
    }

    /**
     * 影子模式同口径只读对比评估：将固定模型 {@code actualServiceId} 并入同一次批量缓存定价读取，
     * 使用同一套 {@link MultiObjectiveRouteScorer#estimateCostFen} 计算原模型与影子推荐模型费用（零 DB 写与零粘性写）。
     */
    public ShadowComparisonOutcome evaluateShadowComparison(UserContext ctx,
                                                            TenantSnapshot tenant,
                                                            ModelOperation operation,
                                                            String body,
                                                            Long actualServiceId,
                                                            Instant requestStartedAt) {
        RoutingPlan shadowPlan = plan(ctx, tenant, operation, body, RouteAliasResolver.AUTO_ALIAS,
                RouteRequestOptions.EMPTY, requestStartedAt, true);
        RoutingPlan.PlannedCandidate shadowTop = shadowPlan.candidates().getFirst();
        Double shadowCostFen = shadowTop.scored().estimatedCostFen();
        Double actualCostFen = null;
        if (actualServiceId != null) {
            if (actualServiceId.equals(shadowTop.service().getServiceId())) {
                actualCostFen = shadowCostFen;
            } else {
                Map<Long, PricingSnapshot> pricingMap = pricingResolver.resolveBatch(
                        tenant.tenantId(), List.of(actualServiceId), requestStartedAt);
                PricingSnapshot actualPricing = pricingMap.getOrDefault(actualServiceId, PricingSnapshot.unpriced());
                actualCostFen = scorer.estimateCostFen(
                        actualPricing, shadowPlan.requestProfile(), shadowPlan.assessment().tier(), false);
            }
        }
        return new ShadowComparisonOutcome(shadowPlan, actualCostFen, shadowCostFen);
    }

    /**
     * 刷新多轮会话粘性映射（仅在实盘调用成功且开启粘性时调用）。
     */
    public void recordSessionStickiness(Long tenantId,
                                        Long apiKeyId,
                                        String sessionId,
                                        Long serviceId,
                                        ComplexityTier tier,
                                        RoutePolicyConfig policy) {
        if (stringRedisTemplate == null || tenantId == null || apiKeyId == null || sessionId == null
                || serviceId == null || tier == null || policy == null || !policy.sessionStickinessEnabled()) {
            return;
        }
        try {
            String key = stickyKey(tenantId, apiKeyId, sessionId);
            String value = serviceId + ":" + tier.level();
            stringRedisTemplate.opsForValue().set(key, value, policy.stickinessTtlSeconds(), TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            recordRedisDegraded("stickiness");
            log.debug("[llm-routing] 写入会话粘性失败（不影响主响应）: tenantId={}", tenantId, e);
        }
    }

    /**
     * 判断租户当前是否满足在 {@code GET /api/v1/openai/models} 中透出 {@code auto} 系列别名的全部实时条件。
     */
    public boolean hasEligibleAutoCandidate(Long tenantId, TenantSnapshot tenant) {
        if (tenantId == null || tenant == null || !properties.isEnabled()) {
            return false;
        }
        TenantPlanEntitlement entitlement = tenant.entitlement();
        if (!entitlement.smartRoutingEnabled()) {
            return false;
        }
        RoutePolicyConfig policy = resolvePolicy(tenantId);
        if (!policy.enabled()) {
            return false;
        }
        RouteCandidateCacheReader.CachedCandidatePool pool = cacheReader.loadCandidatePool(tenantId);
        if (pool == null || pool.entries() == null || pool.entries().isEmpty()) {
            return false;
        }
        Set<Long> callableIds = new HashSet<>(safeCallableIds(tenantId));
        if (callableIds.isEmpty()) {
            return false;
        }
        for (RouteCandidateCacheReader.CachedCandidateEntry entry : pool.entries()) {
            if (entry.service() == null || !callableIds.contains(entry.service().getServiceId())
                    || !entry.participateInAuto()) {
                continue;
            }
            RouteCandidateDescriptor desc = entry.toDescriptor();
            UpstreamProtocol chatProto = desc.protocolFor(ModelOperation.CHAT_COMPLETIONS);
            if (chatProto != null && LlmPlanPolicy.isProtocolAllowed(entitlement, chatProto)) {
                return true;
            }
            UpstreamProtocol respProto = desc.protocolFor(ModelOperation.RESPONSES);
            if (respProto != null && LlmPlanPolicy.isProtocolAllowed(entitlement, respProto)) {
                return true;
            }
        }
        return false;
    }

    /** 将持久化策略实体（可空）解析为生效策略值对象。 */
    public RoutePolicyConfig resolvePolicy(Long tenantId) {
        return toPolicyConfig(cacheReader.loadPolicy(tenantId));
    }

    /** 将策略 DO 转换为生效不可变策略快照（无行时付费租户默认启用 BALANCED）。 */
    public RoutePolicyConfig toPolicyConfig(LlmRoutePolicyDO row) {
        if (row == null) {
            return RoutePolicyConfig.defaultConfig(properties.isDefaultEnabledForPaidTenants());
        }
        RouteStrategy strategy = RouteStrategy.parseOrNull(row.getDefaultStrategy());
        if (strategy == null) {
            strategy = RouteStrategy.BALANCED;
        }
        RouteWeights customWeights = null;
        if (row.getWeightCapability() != null && row.getWeightCost() != null
                && row.getWeightLatency() != null && row.getWeightAvailability() != null
                && row.getWeightCapability() + row.getWeightCost()
                + row.getWeightLatency() + row.getWeightAvailability() == RouteWeights.TOTAL_WEIGHT) {
            customWeights = new RouteWeights(
                    row.getWeightCapability(), row.getWeightCost(),
                    row.getWeightLatency(), row.getWeightAvailability());
        }
        UnpricedModelPolicy unpriced = UnpricedModelPolicy.parseOrNull(row.getUnpricedModelPolicy());
        if (unpriced == null) {
            unpriced = UnpricedModelPolicy.MEDIAN_FALLBACK;
        }
        int ttl = row.getStickinessTtlSeconds() == null
                ? RoutePolicyConfig.DEFAULT_STICKINESS_TTL_SECONDS
                : Math.max(60, Math.min(86400, row.getStickinessTtlSeconds()));
        int attempts = row.getMaxFailoverAttempts() == null
                ? RoutePolicyConfig.DEFAULT_MAX_FAILOVER_ATTEMPTS
                : Math.max(1, Math.min(5, row.getMaxFailoverAttempts()));
        return new RoutePolicyConfig(
                Integer.valueOf(1).equals(row.getEnabled()),
                strategy,
                customWeights,
                !Integer.valueOf(0).equals(row.getSessionStickinessEnabled()),
                ttl,
                attempts,
                unpriced,
                Integer.valueOf(1).equals(row.getShadowModeEnabled()),
                row.getVersion() == null ? 0L : row.getVersion(),
                true);
    }

    private EvaluationContext evaluatePool(TenantSnapshot tenant,
                                           RequestProfile requestProfile,
                                           ComplexityAssessment assessment,
                                           RoutePolicyConfig policy,
                                           RouteWeights effectiveWeights,
                                           Long stickyServiceId,
                                           Instant requestStartedAt,
                                           boolean shadowReadOnly,
                                           boolean ignoreApiMaxOutputLimit) {
        RouteCandidateCacheReader.CachedCandidatePool pool = cacheReader.loadCandidatePool(tenant.tenantId());
        if (pool == null || pool.entries() == null || pool.entries().isEmpty()) {
            return new EvaluationContext(List.of(),
                    new HardConstraintFilter.FilterOutcome(List.of(), List.of(), List.of()));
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
            if (callableIds != null && !callableIds.contains(sid)) {
                continue;
            }
            descriptors.add(entry.toDescriptor());
            entryById.put(sid, entry);
            candidateIds.add(sid);
        }
        if (descriptors.isEmpty()) {
            return new EvaluationContext(List.of(),
                    new HardConstraintFilter.FilterOutcome(List.of(), List.of(), List.of()));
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
            boolean cbOpen = circuitBreaker.isOpen(String.valueOf(sid));
            ModelRuntimeMetricsTracker.TelemetryView telemetry = telemetryByService.getOrDefault(
                    sid, ModelRuntimeMetricsTracker.TelemetryView.HEALTHY_EMPTY);
            RateHeadroom headroom = computeRateHeadroom(desc, entitlement, rateUsageByService.get(sid));
            runtimeByService.put(sid, new CandidateRuntimeSnapshot(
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
                    unavailableBudgetIds.contains(sid),
                    pricingByService.getOrDefault(sid, PricingSnapshot.unpriced())));
        }

        HardConstraintFilter.FilterOutcome filterOutcome = hardConstraintFilter.filter(
                descriptors, runtimeByService, requestProfile, assessment,
                entitlement, properties.getContextWindowSafetyRatio(), ignoreApiMaxOutputLimit);
        if (filterOutcome.qualified().isEmpty()) {
            return new EvaluationContext(List.of(), filterOutcome);
        }

        MultiObjectiveRouteScorer.ScoringOutcome scoringOutcome = scorer.scoreAndRankWithDetails(
                filterOutcome.qualified(),
                runtimeByService,
                profileResolver,
                requestProfile,
                assessment,
                effectiveWeights,
                policy.unpricedModelPolicy(),
                stickyServiceId,
                properties.getStickinessBonus(),
                properties.getTelemetry().getMinLatencySamples());

        List<MultiObjectiveRouteScorer.ScoredCandidate> ranked = scoringOutcome.ranked();
        List<RoutingPlan.PlannedCandidate> planned = new ArrayList<>(ranked.size());
        for (MultiObjectiveRouteScorer.ScoredCandidate item : ranked) {
            RouteCandidateCacheReader.CachedCandidateEntry raw = entryById.get(item.candidate().serviceId());
            if (raw == null) {
                continue;
            }
            UpstreamProtocol protocol = item.candidate().protocolFor(requestProfile.operation());
            planned.add(new RoutingPlan.PlannedCandidate(raw.service(), protocol, item));
        }
        List<HardConstraintFilter.RejectedCandidate> allRejected = filterOutcome.rejected();
        if (!scoringOutcome.gateRejected().isEmpty()) {
            List<HardConstraintFilter.RejectedCandidate> merged = new ArrayList<>(
                    filterOutcome.rejected().size() + scoringOutcome.gateRejected().size());
            merged.addAll(filterOutcome.rejected());
            merged.addAll(scoringOutcome.gateRejected());
            allRejected = List.copyOf(merged);
        }
        return new EvaluationContext(List.copyOf(planned),
                new HardConstraintFilter.FilterOutcome(
                        filterOutcome.qualified(), filterOutcome.runtimeDegraded(), allRejected));
    }

    private ComplexityAssessment classifySafely(RequestProfile profile, ClassificationInvocationMode invocationMode) {
        try {
            return complexityClassifier.classify(
                    profile, properties.getLowConfidenceEscalationThreshold(), invocationMode);
        } catch (RuntimeException e) {
            log.warn("[llm-routing] 复杂度分类器异常，安全降级为 L2_MODERATE", e);
            return new ComplexityAssessment(ComplexityTier.L2_MODERATE,
                    com.yonagi.verse.modules.llm.domain.routing.TaskDomain.GENERAL, 40, 0.50D, false);
        }
    }

    private StickyChoice lookupStickiness(Long tenantId, Long apiKeyId, String sessionId, ComplexityTier currentTier) {
        if (stringRedisTemplate == null) {
            return StickyChoice.NONE;
        }
        try {
            String raw = stringRedisTemplate.opsForValue().get(stickyKey(tenantId, apiKeyId, sessionId));
            if (raw == null || raw.isBlank()) {
                return StickyChoice.NONE;
            }
            int sep = raw.indexOf(':');
            long serviceId = Long.parseLong(sep > 0 ? raw.substring(0, sep) : raw);
            int prevLevel = sep > 0 ? Integer.parseInt(raw.substring(sep + 1)) : currentTier.level();
            // 任务复杂度跃升 >= 2 档（如 L1 简单闲聊突变为 L3/L4 深度推理）时主动打破粘性避免弱模型硬扛难题
            if (currentTier.level() - prevLevel >= STICKINESS_BREAK_TIER_DELTA) {
                return StickyChoice.BROKEN_ESCALATION;
            }
            return new StickyChoice(serviceId, false);
        } catch (RuntimeException e) {
            recordRedisDegraded("stickiness");
            return StickyChoice.NONE;
        }
    }

    private Map<Long, RateLimiter.ModelRateUsage> peekRateSafely(List<Long> candidateIds) {
        try {
            return rateLimiter.peekModelUsage(candidateIds);
        } catch (RuntimeException e) {
            recordRedisDegraded("rate_peek");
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

    private void requireSupportedOperation(ModelOperation operation) {
        if (operation != ModelOperation.CHAT_COMPLETIONS && operation != ModelOperation.RESPONSES) {
            throw new ClientException("智能模型路由当前仅支持 Chat Completions 与 Responses 操作",
                    LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }
    }

    private void requireGlobalEnabled() {
        if (!properties.isEnabled()) {
            throw new ClientException("智能模型路由能力暂不可用，请稍后重试或指定具体模型",
                    LlmForwardErrorCodeEnum.ROUTER_FAILED);
        }
    }

    private void requirePlanEntitled(TenantSnapshot tenant) {
        if (tenant == null || !tenant.entitlement().smartRoutingEnabled()) {
            throw new ClientException("当前方案不支持智能模型路由能力，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
    }

    private String stickyKey(Long tenantId, Long apiKeyId, String sessionId) {
        return RedisKeyConstant.LLM_ROUTING_STICKY_KEY + tenantId + ":" + apiKeyId + ":" + sha256(sessionId);
    }

    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不支持 SHA-256", e);
        }
    }

    private void recordDecision(String outcome, String strategy, String complexity,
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

    private void recordStickinessMetric(String result) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.stickiness", "result", result).increment();
        }
    }

    private void recordRedisDegraded(String component) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.redis.degraded", "component", component).increment();
        }
    }

    private record StickyChoice(Long serviceId, boolean brokenByEscalation) {
        private static final StickyChoice NONE = new StickyChoice(null, false);
        private static final StickyChoice BROKEN_ESCALATION = new StickyChoice(null, true);
    }

    private record RateHeadroom(double ratio, boolean saturated) {
    }

    private record EvaluationContext(
            List<RoutingPlan.PlannedCandidate> candidates,
            HardConstraintFilter.FilterOutcome filterOutcome) {
    }

    /** 影子模式同口径对比评估输出。 */
    public record ShadowComparisonOutcome(
            /** 影子路由计划（已通过全部过滤与排序）。 */
            RoutingPlan shadowPlan,
            /** 实际执行模型的同口径估算单次费用（CNY 分；未定价为空）。 */
            Double actualEstimatedCostFen,
            /** 影子首选推荐模型的同口径估算单次费用（CNY 分；未定价为空）。 */
            Double shadowEstimatedCostFen
    ) {
    }

    /** 只读 Dry-Run 模拟结果快照。 */
    public record SimulationOutcome(
            /** 租户生效路由策略。 */
            RoutePolicyConfig policy,
            /** 本次模拟生效策略。 */
            RouteStrategy effectiveStrategy,
            /** 本次模拟生效四维权重。 */
            RouteWeights effectiveWeights,
            /** 提取的请求特征。 */
            RequestProfile requestProfile,
            /** 判定的复杂度与领域。 */
            ComplexityAssessment assessment,
            /** 按综合得分排序的合格候选列表。 */
            List<RoutingPlan.PlannedCandidate> rankedCandidates,
            /** 被淘汰候选及原因列表。 */
            List<HardConstraintFilter.RejectedCandidate> rejectedCandidates,
            /** 模拟决策耗时（毫秒）。 */
            long routeLatencyMs
    ) {
    }
}
