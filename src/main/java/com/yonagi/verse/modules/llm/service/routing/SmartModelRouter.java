package com.yonagi.verse.modules.llm.service.routing;

import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.PlaygroundModelParameterPolicy;
import com.yonagi.verse.modules.llm.api.RouteRateLimitException;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.LlmPlanPolicy;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.domain.routing.CandidateRuntimeSnapshot;
import com.yonagi.verse.modules.llm.domain.routing.ClassificationInvocationMode;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityClassifier;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.CooldownReason;
import com.yonagi.verse.modules.llm.domain.routing.DynamicStickinessPolicy;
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
import com.yonagi.verse.modules.llm.domain.routing.SessionIdentity;
import com.yonagi.verse.modules.llm.domain.routing.StickyAnchorState;
import com.yonagi.verse.modules.llm.domain.routing.StickyMigrationReason;
import com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.routing.ModelRuntimeMetricsTracker;
import com.yonagi.verse.modules.llm.infra.routing.SessionStickinessStore;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.llm.service.UpstreamFailureException;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Verse 智能模型路由核心引擎（五阶段路由漏斗编排，支持默认 {@code auto} 组与自定义命名路由组 {@code auto:<slug>}）。
 *
 * <p>三级开关门控不变量：</p>
 * <ol>
 *     <li>平台总开关（{@code verse.llm.routing.enabled}）与租户套餐权益（{@code smartRoutingEnabled}）；</li>
 *     <li>租户级智能路由功能总开关（{@code auto} 策略行的 {@code enabled}）：关闭后全量 {@code auto} 与所有自定义路由组均不可用；</li>
 *     <li>路由组级开关：默认 {@code auto} 组由 {@code defaultGroupEnabled} 独立控制（关闭不影响已启用的自定义组），各自定义组由自身 {@code enabled} 独立控制。</li>
 * </ol>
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
    private final DynamicStickinessPolicy dynamicStickinessPolicy;
    private final SessionStickinessStore stickinessStore;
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
                            DynamicStickinessPolicy dynamicStickinessPolicy,
                            SessionStickinessStore stickinessStore) {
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
        this.dynamicStickinessPolicy = dynamicStickinessPolicy == null
                ? new DynamicStickinessPolicy() : dynamicStickinessPolicy;
        this.stickinessStore = stickinessStore == null
                ? new SessionStickinessStore(null) : stickinessStore;
    }

    /** 兼容既有 14 参构造器（供遗留单元测试直接实例化）。 */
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
                            StringRedisTemplate stringRedisTemplate) {
        this(properties, cacheReader, serviceMapper, featureExtractor, complexityClassifier,
                hardConstraintFilter, profileResolver, scorer, pricingResolver, circuitBreaker,
                rateLimiter, budgetPort, metricsTracker,
                new DynamicStickinessPolicy(), new SessionStickinessStore(stringRedisTemplate));
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        if (this.stickinessStore != null) {
            this.stickinessStore.setMeterRegistry(meterRegistry);
        }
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
     * @param rawModel         原始请求模型别名（{@code auto} / {@code auto:*}）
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
        TargetGroupResolution target = resolveActiveTargetGroup(tenant.tenantId(), resolved, shadowReadOnly, startNanos);
        RoutePolicyConfig policy = target.policy();

        RequestProfile requestProfile = featureExtractor.extract(body, operation);
        SessionIdentity sessionIdentity = SessionIdentity.resolve(requestProfile, resolved.sessionId());

        // Responses API previous_response_id 响应链强绑定直达路径（不受租户软粘性开关控制，严禁跨模型切换）。
        if (!shadowReadOnly && operation == ModelOperation.RESPONSES
                && isResponsesBindingEnabled() && sessionIdentity.isResponsesBinding()) {
            return planResponsesPinned(
                    ctx, tenant, resolved, target, requestProfile, sessionIdentity, requestStartedAt, startNanos);
        }

        ComplexityAssessment assessment = classifySafely(
                requestProfile, shadowReadOnly ? ClassificationInvocationMode.TENANT_SHADOW : ClassificationInvocationMode.LIVE);
        boolean strategyOverridden = resolved.explicitStrategy() != null;
        RouteStrategy effectiveStrategy = strategyOverridden ? resolved.explicitStrategy() : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, strategyOverridden);
        boolean usingCustomWeights = !strategyOverridden && policy.customWeights() != null;

        boolean dynamicMode = isDynamicStickinessMode();
        if (!shadowReadOnly && dynamicMode && policy.sessionStickinessEnabled()
                && sessionIdentity.isInvalidPromptCacheKey()) {
            recordStickinessMetric(SessionIdentity.Source.PROMPT_CACHE_KEY.metricTag(), "invalid_skipped");
        }

        String stickyGroup = resolved.stickyGroupKey();
        boolean softStickyActive = !shadowReadOnly && policy.sessionStickinessEnabled()
                && ctx != null && ctx.getApiKeyId() != null;

        StickyLookup stickyLookup;
        if (!softStickyActive) {
            stickyLookup = StickyLookup.NONE;
        } else if (dynamicMode) {
            stickyLookup = sessionIdentity.isSoftStickiness()
                    ? lookupDynamicStickiness(tenant.tenantId(), ctx.getApiKeyId(), stickyGroup, sessionIdentity, assessment.tier())
                    : StickyLookup.NONE;
        } else {
            stickyLookup = resolved.sessionId() != null
                    ? lookupStaticStickiness(tenant.tenantId(), ctx.getApiKeyId(), stickyGroup, resolved.sessionId(), assessment.tier())
                    : StickyLookup.NONE;
        }

        EvaluationContext eval = evaluatePool(
                tenant, requestProfile, assessment, policy, effectiveStrategy, effectiveWeights,
                usingCustomWeights, target.explicitMemberIds(), stickyLookup, dynamicMode,
                requestStartedAt, shadowReadOnly, false);

        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (eval.candidates().isEmpty()) {
            recordDecision("no_candidate", effectiveStrategy.name(), assessment.tier().name(), shadowReadOnly, startNanos);
            if (!eval.filterOutcome().runtimeDegraded().isEmpty()) {
                throw new ClientException("当前路由组符合条件的模型均暂不可用（熔断、冷却、限流或预算已达上限），请稍后重试",
                        LlmForwardErrorCodeEnum.ROUTER_FAILED);
            }
            String emptyMsg = resolved.isCustomGroup()
                    ? "自定义路由组 " + resolved.normalizedAlias() + " 中没有满足请求能力、协议或上下文要求的可用模型"
                    : "当前租户没有满足请求能力、协议或上下文要求的可用模型";
            throw new ClientException(emptyMsg, LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }

        Long topServiceId = eval.candidates().getFirst().service().getServiceId();
        boolean stickyHit = stickyLookup.candidateStickyId() != null
                && !eval.migrationReason().isLatencyBackoff()
                && stickyLookup.candidateStickyId().equals(topServiceId);

        if (softStickyActive) {
            if (dynamicMode && sessionIdentity.isSoftStickiness()) {
                String stickyOutcome = classifyDynamicStickinessResult(stickyLookup, eval, stickyHit);
                recordStickinessMetric(sessionIdentity.metricSourceTag(), stickyOutcome);
            } else if (!dynamicMode && resolved.sessionId() != null) {
                String stickyOutcome = stickyLookup.brokenByEscalation() ? "broken_escalation"
                        : stickyLookup.candidateStickyId() == null ? "miss"
                        : stickyHit ? "hit" : "broken_unavailable";
                // FINDING-05: STATIC 模式与 DYNAMIC 模式统一使用双标签，彻底杜绝 Prometheus 标签数冲突。
                recordStickinessMetric(SessionIdentity.Source.HEADER_SESSION_ID.metricTag(), stickyOutcome);
            }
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
                stickyHit,
                false,
                sessionIdentity,
                stickyLookup.anchor(),
                eval.migrationReason(),
                eval.poolHealthyMedianLatencyMs(),
                eval.expectedStickyCachedTokens(),
                eval.stickyAnchorUnhealthy());
    }

    private RoutingPlan planResponsesPinned(UserContext ctx,
                                            TenantSnapshot tenant,
                                            RouteAliasResolver.ResolvedRouteRequest resolved,
                                            TargetGroupResolution target,
                                            RequestProfile requestProfile,
                                            SessionIdentity sessionIdentity,
                                            Instant requestStartedAt,
                                            long startNanos) {
        RoutePolicyConfig policy = target.policy();
        boolean strategyOverridden = resolved.explicitStrategy() != null;
        RouteStrategy effectiveStrategy = strategyOverridden ? resolved.explicitStrategy() : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, strategyOverridden);

        if (sessionIdentity.isInvalidPreviousResponseId() || ctx == null || ctx.getApiKeyId() == null) {
            recordResponsesBindingMetric("lookup", "miss");
            recordDecision("response_chain_not_found", effectiveStrategy.name(), "NONE", false, startNanos);
            throw new ClientException(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_NOT_FOUND);
        }

        Optional<SessionStickinessStore.ResponsesBinding> bindingOpt;
        try {
            bindingOpt = stickinessStore.lookupResponsesBinding(
                    tenant.tenantId(), ctx.getApiKeyId(), sessionIdentity.key());
        } catch (SessionStickinessStore.ResponsesBindingStoreException e) {
            // INV-05: Responses 强绑定遇 Redis 异常严格 Fail-Closed，严禁盲切他模引发上下文错乱。
            recordResponsesBindingMetric("lookup", "redis_error");
            recordDecision("response_chain_redis_error", effectiveStrategy.name(), "NONE", false, startNanos);
            throw new ClientException("查询响应链映射时存储暂不可用，为避免跨模型上下文错乱已中止转发，请稍后重试",
                    LlmForwardErrorCodeEnum.ROUTER_FAILED);
        }
        if (bindingOpt.isEmpty()) {
            recordResponsesBindingMetric("lookup", "miss");
            recordDecision("response_chain_not_found", effectiveStrategy.name(), "NONE", false, startNanos);
            throw new ClientException(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_NOT_FOUND);
        }
        SessionStickinessStore.ResponsesBinding binding = bindingOpt.get();

        // FINDING-10: 强绑定直达路径使用 PINNED_FAST_PATH 跳过 ONNX 推理，零争抢省去最高 35ms 延迟。
        ComplexityAssessment assessment = classifySafely(
                requestProfile, ClassificationInvocationMode.PINNED_FAST_PATH);

        RouteCandidateCacheReader.CachedCandidatePool pool = cacheReader.loadCandidatePool(tenant.tenantId());
        RouteCandidateCacheReader.CachedCandidateEntry boundEntry = null;
        if (pool != null && pool.entries() != null) {
            for (RouteCandidateCacheReader.CachedCandidateEntry entry : pool.entries()) {
                if (entry != null && entry.service() != null
                        && Long.valueOf(binding.serviceId()).equals(entry.service().getServiceId())) {
                    boundEntry = entry;
                    break;
                }
            }
        }
        Set<Long> callableIds = new HashSet<>(safeCallableIds(tenant.tenantId()));
        if (boundEntry == null || !callableIds.contains(binding.serviceId())) {
            recordResponsesBindingMetric("lookup", "unavailable");
            recordDecision("response_chain_unavailable", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
            throw new ClientException(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
        }

        // FINDING-07: 校验原模型 provider 与 modelName 未发生配置漂移（防止改绑模型后错打原 responseId）。
        LlmServiceDO boundService = boundEntry.service();
        if (!matchesBoundConfig(binding, boundService)) {
            recordResponsesBindingMetric("lookup", "unavailable");
            recordDecision("response_chain_unavailable", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
            throw new ClientException("previous_response_id 对应原模型配置已变更，请移除 previous_response_id 重建新会话",
                    LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
        }

        // OPEN-04(1) & OPEN-04(2): 自定义组严格核验成员归属；默认 auto 组仅关闭 participate_in_auto=0 且启用健康时按 Smooth Drain 平滑收尾。
        boolean draining = false;
        if (target.explicitMemberIds() != null) {
            if (!target.explicitMemberIds().contains(binding.serviceId())) {
                recordResponsesBindingMetric("lookup", "unavailable");
                recordDecision("response_chain_unavailable", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
                throw new ClientException("previous_response_id 对应原模型不在当前自定义路由组中，请改用原路由组或重建新会话",
                        LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
            }
        } else if (!boundEntry.participateInAuto()) {
            draining = true;
        }

        RouteCandidateDescriptor desc = boundEntry.toDescriptor();
        List<Long> singleId = List.of(binding.serviceId());
        Map<Long, PricingSnapshot> pricingMap = pricingResolver.resolveBatch(
                tenant.tenantId(), singleId, requestStartedAt);
        Map<Long, RateLimiter.ModelRateUsage> rateMap = peekRateSafely(singleId);
        // 强绑定仅锁定单一候选且禁止 failover：跳过无锁软预算提示，避免将预算账本瞬时不可用（应由执行期 begin/permit 抛 503 重试）
        // 误映为 400 A000816 诱导客户端销毁会话链，同时节省热路径 1~2 次冗余 DB 查询。
        Map<Long, ModelRuntimeMetricsTracker.TelemetryView> telemetryMap = metricsTracker.snapshotBatch(singleId);

        TenantPlanEntitlement entitlement = tenant.entitlement();
        ModelRuntimeMetricsTracker.TelemetryView telemetry = telemetryMap.getOrDefault(
                binding.serviceId(), ModelRuntimeMetricsTracker.TelemetryView.HEALTHY_EMPTY);
        RateHeadroom headroom = computeRateHeadroom(desc, entitlement, rateMap.get(binding.serviceId()));
        CandidateRuntimeSnapshot runtime = new CandidateRuntimeSnapshot(
                binding.serviceId(),
                circuitBreaker.isOpen(String.valueOf(binding.serviceId())),
                telemetry.cooldownRemainingMs(),
                telemetry.ewmaTtftMs(),
                telemetry.ewmaE2eMs(),
                telemetry.samples(),
                telemetry.successRate(),
                headroom.ratio(),
                telemetry.recoveryRampFactor(),
                headroom.saturated(),
                false,
                pricingMap.getOrDefault(binding.serviceId(), PricingSnapshot.unpriced()),
                telemetry.ttftSamples(),
                telemetry.cooldownReason());

        // 跳过 participate_in_auto 校验（自定义组成员已在上文校验，默认组 participate_in_auto=0 走 Smooth Drain）。
        HardConstraintFilter.FilterOutcome filterOutcome = hardConstraintFilter.filter(
                List.of(desc), Map.of(binding.serviceId(), runtime), requestProfile, assessment,
                entitlement, properties.getContextWindowSafetyRatio(), false, false);
        if (filterOutcome.qualified().isEmpty()) {
            if (!filterOutcome.runtimeDegraded().isEmpty()) {
                if (runtime.circuitOpen()) {
                    recordResponsesBindingMetric("lookup", "unavailable");
                    recordDecision("response_chain_unavailable", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
                    throw new ClientException("previous_response_id 对应原模型已熔断，请移除 previous_response_id 重建新会话",
                            LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
                }
                if (runtime.cooldownRemainingMs() > 0L) {
                    if (runtime.cooldownReason() == CooldownReason.RATE_LIMIT) {
                        long retryAfter = Math.max(1L, (runtime.cooldownRemainingMs() + 999L) / 1_000L);
                        recordResponsesBindingMetric("lookup", "rate_limited");
                        recordDecision("response_chain_rate_limited", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
                        throw new RouteRateLimitException(
                                "previous_response_id 对应原模型触发限流冷却，请在 " + retryAfter + " 秒后重试",
                                LlmForwardErrorCodeEnum.RESPONSE_CHAIN_RATE_LIMITED, retryAfter);
                    }
                    recordResponsesBindingMetric("lookup", "unavailable");
                    recordDecision("response_chain_unavailable", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
                    throw new ClientException(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
                }
                if (runtime.modelRateSaturated()) {
                    long retryAfter = currentMinuteRemainingSeconds(requestStartedAt);
                    recordResponsesBindingMetric("lookup", "rate_limited");
                    recordDecision("response_chain_rate_limited", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
                    throw new RouteRateLimitException(
                            "previous_response_id 对应原模型本分钟限流配额已满，请在 " + retryAfter + " 秒后重试",
                            LlmForwardErrorCodeEnum.RESPONSE_CHAIN_RATE_LIMITED, retryAfter);
                }
            }
            recordResponsesBindingMetric("lookup", "unavailable");
            recordDecision("response_chain_unavailable", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
            throw new ClientException(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
        }

        MultiObjectiveRouteScorer.ScoringOutcome scoringOutcome = scorer.scoreAndRankWithDetails(
                List.of(desc), Map.of(binding.serviceId(), runtime), profileResolver,
                requestProfile, assessment, effectiveWeights, policy.unpricedModelPolicy(),
                properties.getTelemetry().getMinLatencySamples(), null,
                new MultiObjectiveRouteScorer.StickinessScoringContext(null, 0.0D, 0L, null));
        MultiObjectiveRouteScorer.ScoredCandidate scored = scoringOutcome.ranked().getFirst();
        UpstreamProtocol protocol = desc.protocolFor(ModelOperation.RESPONSES);
        RoutingPlan.PlannedCandidate planned = new RoutingPlan.PlannedCandidate(boundService, protocol, scored);

        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        recordResponsesBindingMetric("lookup", draining ? "hit_draining" : "hit");
        recordStickinessMetric(SessionIdentity.Source.PREVIOUS_RESPONSE_ID.metricTag(), "hit");
        recordDecision("success", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);

        return new RoutingPlan(
                resolved.normalizedAlias(),
                effectiveStrategy,
                effectiveWeights,
                assessment,
                requestProfile,
                policy,
                List.of(planned),
                List.of(),
                latencyMs,
                resolved.sessionId(),
                true,
                true,
                sessionIdentity,
                StickyAnchorState.EMPTY,
                StickyMigrationReason.NONE,
                0.0D,
                0L,
                false);
    }

    /**
     * 只读 Dry-Run 模拟评估（默认评估全局 {@code auto} 组，兼容既有 5 参签名）。
     */
    public SimulationOutcome simulate(TenantSnapshot tenant,
                                      ModelOperation operation,
                                      String body,
                                      RouteStrategy overrideStrategy,
                                      Instant requestStartedAt) {
        return simulate(tenant, operation, body, RouteAliasResolver.AUTO_ALIAS, overrideStrategy, requestStartedAt);
    }

    /**
     * 只读 Dry-Run 模拟评估（支持指定默认 {@code auto}、内置策略别名或任意自定义命名路由组，允许模拟停用组以便上线前调试）。
     */
    public SimulationOutcome simulate(TenantSnapshot tenant,
                                      ModelOperation operation,
                                      String body,
                                      String rawRouteAlias,
                                      RouteStrategy overrideStrategy,
                                      Instant requestStartedAt) {
        long startNanos = System.nanoTime();
        requireSupportedOperation(operation);
        requirePlanEntitled(tenant);
        String aliasInput = (rawRouteAlias == null || rawRouteAlias.isBlank())
                ? RouteAliasResolver.AUTO_ALIAS : rawRouteAlias.trim();
        RouteAliasResolver.ResolvedRouteRequest resolved = RouteAliasResolver.resolve(aliasInput, RouteRequestOptions.EMPTY);
        TenantPoliciesSnapshot snapshot = loadTenantPolicies(tenant.tenantId());

        RoutePolicyConfig policy;
        Set<Long> explicitMemberIds = null;
        if (resolved.isCustomGroup()) {
            ResolvedCustomGroup group = snapshot.customGroupsByAlias().get(resolved.targetPolicyAlias());
            if (group == null) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_NOT_EXIST);
            }
            policy = group.policy();
            explicitMemberIds = group.memberServiceIds();
        } else {
            policy = snapshot.defaultPolicy();
        }

        RequestProfile requestProfile = featureExtractor.extract(body, operation);
        ComplexityAssessment assessment = classifySafely(requestProfile, ClassificationInvocationMode.DRY_RUN);
        RouteStrategy effectiveExplicit = overrideStrategy != null ? overrideStrategy : resolved.explicitStrategy();
        boolean overridden = effectiveExplicit != null;
        RouteStrategy effectiveStrategy = overridden ? effectiveExplicit : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, overridden);

        EvaluationContext eval = evaluatePool(
                tenant, requestProfile, assessment, policy, effectiveStrategy, effectiveWeights,
                !overridden && policy.customWeights() != null, explicitMemberIds, StickyLookup.NONE,
                isDynamicStickinessMode(), requestStartedAt, false, false);
        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        return new SimulationOutcome(
                policy, effectiveStrategy, effectiveWeights, requestProfile, assessment,
                eval.candidates(), eval.filterOutcome().rejected(), latencyMs);
    }

    /**
     * 执行 PlayGround 工作台专用路由规划（支持默认 {@code auto} 别名与自定义命名路由组，跳过普通 API {@code max_output_tokens} 硬过滤）。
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
        TargetGroupResolution target = resolveActiveTargetGroup(tenant.tenantId(), resolved, false, startNanos);
        RoutePolicyConfig policy = target.policy();

        RequestProfile requestProfile = featureExtractor.extract(body, ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment assessment = classifySafely(requestProfile, ClassificationInvocationMode.LIVE);
        boolean strategyOverridden = resolved.explicitStrategy() != null;
        RouteStrategy effectiveStrategy = strategyOverridden ? resolved.explicitStrategy() : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, strategyOverridden);

        EvaluationContext eval = evaluatePool(
                tenant, requestProfile, assessment, policy, effectiveStrategy, effectiveWeights,
                !strategyOverridden && policy.customWeights() != null, target.explicitMemberIds(), StickyLookup.NONE,
                isDynamicStickinessMode(), requestStartedAt, false, true);

        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (eval.candidates().isEmpty()) {
            recordDecision("no_candidate", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);
            if (!eval.filterOutcome().runtimeDegraded().isEmpty()) {
                throw new ClientException("当前路由组符合条件的模型均暂不可用（熔断、冷却、限流或预算已达上限），请稍后重试",
                        LlmForwardErrorCodeEnum.ROUTER_FAILED);
            }
            boolean rejectedByContext = eval.filterOutcome().rejected().stream()
                    .anyMatch(item -> HardConstraintFilter.REASON_CONTEXT_WINDOW_INSUFFICIENT.equals(item.reason()));
            if (rejectedByContext) {
                throw PlaygroundModelParameterPolicy.contextLimitException();
            }
            throw new ClientException("当前路由组没有满足请求能力、协议或上下文要求的可用模型",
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
     * 影子模式同口径只读对比评估（固定针对租户默认 {@code auto} 策略运行，零 DB 写与零粘性写）。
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
     * 刷新多轮会话粘性映射（v1 STATIC 兼容入口；DYNAMIC 模式请统一经由 {@link #onAutoExecutionSuccess} 原子提交）。
     */
    public void recordSessionStickiness(Long tenantId,
                                        Long apiKeyId,
                                        String sessionId,
                                        Long serviceId,
                                        ComplexityTier tier,
                                        RoutePolicyConfig policy) {
        if (tenantId == null || apiKeyId == null || sessionId == null
                || serviceId == null || tier == null || policy == null || !policy.sessionStickinessEnabled()) {
            return;
        }
        stickinessStore.writeStaticAnchor(
                tenantId, apiKeyId, stickyGroupSegment(policy.routeAlias()),
                sessionId, serviceId, tier.level(), policy.stickinessTtlSeconds());
    }

    /**
     * 智能路由终态成功统一回调（严格在预算终态结算与审计发布之后调用，零二次响应 JSON 解析）：
     * <ol>
     *     <li>汇总智能路由真实 Prompt Cache 输入与命中 Token 指标；</li>
     *     <li>若为 Responses 请求且终态有效（{@code error == null && (status == null || "completed")}）且 {@code id} 合法，
     *     无论租户是否开启软粘性均自动写入 {@code response_id -> serviceId} 强绑定；</li>
     *     <li>非强绑定且开启软粘性时，按模式执行 v2 Lua CAS 提交（含自适应慢判定与迁移成功打点）或 v1 静态刷新。</li>
     * </ol>
     */
    public void onAutoExecutionSuccess(UserContext ctx,
                                       TenantSnapshot tenant,
                                       RoutingPlan plan,
                                       LlmServiceDO actualService,
                                       ModelOperation operation,
                                       long ttftMs,
                                       long e2eMs,
                                       JSONObject responseEnvelope,
                                       UsageBreakdown normalizedUsage) {
        if (plan == null || actualService == null || tenant == null) {
            return;
        }
        try {
            recordCacheTokenTelemetry(plan, actualService, normalizedUsage);

            if (operation == ModelOperation.RESPONSES && isResponsesBindingEnabled()
                    && ctx != null && ctx.getApiKeyId() != null && responseEnvelope != null) {
                recordResponsesBindingIfTerminalValid(tenant.tenantId(), ctx.getApiKeyId(), actualService, responseEnvelope);
            }

            if (plan.pinned() || !plan.policy().sessionStickinessEnabled()
                    || ctx == null || ctx.getApiKeyId() == null) {
                return;
            }

            if (!isDynamicStickinessMode()) {
                recordSessionStickiness(tenant.tenantId(), ctx.getApiKeyId(), plan.sessionId(),
                        actualService.getServiceId(), plan.assessment().tier(), plan.policy());
                return;
            }

            SessionIdentity identity = plan.sessionIdentity();
            if (!identity.isSoftStickiness()) {
                return;
            }

            StickyAnchorState anchor = plan.stickyAnchor();
            boolean hitOriginalAnchor = anchor.hasActiveAnchor()
                    && actualService.getServiceId().equals(anchor.serviceId());
            long expectedCached = hitOriginalAnchor ? plan.expectedStickyCachedTokens() : 0L;
            Long actualOutputTokens = normalizedUsage == null ? null : normalizedUsage.outputTokens();
            boolean slow = dynamicStickinessPolicy.isSlowResponse(
                    plan.requestProfile().stream(),
                    ttftMs,
                    e2eMs,
                    plan.requestProfile().estimatedInputTokens(),
                    expectedCached,
                    actualOutputTokens,
                    plan.assessment().tier(),
                    plan.poolHealthyMedianLatencyMs(),
                    properties.toDynamicStickinessConfig());

            String groupSegment = stickyGroupSegment(plan.policy().routeAlias());
            SessionStickinessStore.AnchorWriteOutcome writeOutcome = stickinessStore.commitDynamicAnchor(
                    tenant.tenantId(),
                    ctx.getApiKeyId(),
                    groupSegment,
                    identity,
                    anchor.generation(),
                    anchor.expectedServiceIdOrZero(),
                    actualService.getServiceId(),
                    plan.assessment().tier().level(),
                    slow,
                    plan.policy().stickinessTtlSeconds());
            if (writeOutcome.metricTag() != null) {
                recordAnchorWriteMetric(identity.metricSourceTag(), writeOutcome.metricTag());
            }

            // FINDING-10: 仅当本次规划触发了迁移且最终实际成功模型 != 原粘性模型时记为成功迁移（回落原模型 A 不计迁移成功）。
            if (plan.migrationReason() != StickyMigrationReason.NONE
                    && anchor.hasActiveAnchor()
                    && !actualService.getServiceId().equals(anchor.serviceId())) {
                recordMigrationMetric(identity.metricSourceTag(), plan.migrationReason().metricTag(), "success");
            }
        } catch (RuntimeException e) {
            log.debug("[llm-routing] 终态成功粘性回调异常（忽略以保护主响应与预算终态）: tenantId={}, serviceId={}",
                    tenant.tenantId(), actualService.getServiceId(), e);
        }
    }

    /**
     * 智能路由终态失败统一回调：在 DYNAMIC 模式下记录迁移失败并在原粘性模型不健康时 CAS 写入墓碑失效原锚点。
     */
    public void onAutoExecutionFailure(UserContext ctx,
                                       TenantSnapshot tenant,
                                       RoutingPlan plan,
                                       boolean stickyAnchorUnhealthy) {
        if (plan == null || tenant == null || plan.pinned()
                || !isDynamicStickinessMode() || !plan.policy().sessionStickinessEnabled()
                || ctx == null || ctx.getApiKeyId() == null) {
            return;
        }
        SessionIdentity identity = plan.sessionIdentity();
        if (!identity.isSoftStickiness()) {
            return;
        }
        try {
            StickyAnchorState anchor = plan.stickyAnchor();
            if (plan.migrationReason() != StickyMigrationReason.NONE && anchor.hasActiveAnchor()) {
                recordMigrationMetric(identity.metricSourceTag(), plan.migrationReason().metricTag(), "failed");
            }
            if (stickyAnchorUnhealthy && anchor.hasActiveAnchor()) {
                String groupSegment = stickyGroupSegment(plan.policy().routeAlias());
                SessionStickinessStore.AnchorWriteOutcome outcome = stickinessStore.invalidateDynamicAnchor(
                        tenant.tenantId(),
                        ctx.getApiKeyId(),
                        groupSegment,
                        identity,
                        anchor.generation(),
                        anchor.serviceId(),
                        plan.policy().stickinessTtlSeconds());
                if (outcome.metricTag() != null) {
                    recordAnchorWriteMetric(identity.metricSourceTag(), outcome.metricTag());
                }
            }
        } catch (RuntimeException e) {
            log.debug("[llm-routing] 终态失败锚点失效回调异常（忽略以保护失败归因）: tenantId={}", tenant.tenantId(), e);
        }
    }

    /**
     * Responses 强绑定穿透执行遇上游实时 HTTP 404 时，立即清理失效绑定键并打点 {@code upstream_404}。
     */
    public void onPinnedResponsesUpstream404(UserContext ctx, TenantSnapshot tenant, RoutingPlan plan) {
        if (plan == null || tenant == null || !plan.pinned()
                || !plan.sessionIdentity().isResponsesBinding() || !plan.sessionIdentity().isPresent()
                || ctx == null || ctx.getApiKeyId() == null) {
            return;
        }
        try {
            recordResponsesBindingMetric("lookup", "upstream_404");
            stickinessStore.deleteResponsesBinding(tenant.tenantId(), ctx.getApiKeyId(), plan.sessionIdentity().key());
        } catch (RuntimeException e) {
            log.debug("[llm-routing] 清理上游 404 Responses 绑定失败（忽略）: tenantId={}", tenant.tenantId(), e);
        }
    }

    /** 返回平台配置的默认 429 冷却秒数（供同步穿透遇上游实时 429 返回动态 Retry-After）。 */
    public long defaultRateLimitCooldownSeconds() {
        return Math.max(1L, properties.getTelemetry().getRateLimitCooldownSeconds());
    }

    /** 计算当前自然分钟剩余秒数（恒返回 {@code [1, 60]}，用于模型级限流饱和动态 Retry-After）。 */
    public static long currentMinuteRemainingSeconds(Instant now) {
        long epochSec = (now == null ? Instant.now() : now).getEpochSecond();
        long rem = 60L - (epochSec % 60L);
        return rem <= 0L ? 60L : rem;
    }

    /**
     * 判断执行期异常是否属于应触发原粘性锚点墓碑失效的健康/鉴权/限流异常（FINDING-03）。
     *
     * <p>客户端 400/404/422 参数错不失效锚点；401/403/408/429/5xx、超时与上游健康异常均触发墓碑失效。</p>
     */
    public static boolean isAnchorInvalidatingFailure(Throwable error) {
        if (error == null) {
            return false;
        }
        if (error instanceof TimeoutException) {
            return true;
        }
        if (error instanceof UpstreamFailureException ufe) {
            Integer status = ufe.getUpstreamStatus();
            if (status != null) {
                if (status == 401 || status == 403 || status == 408 || status == 429 || status >= 500) {
                    return true;
                }
                if (status >= 400 && status < 500) {
                    return false;
                }
            }
            return ufe.isUpstreamHealthFailure();
        }
        return false;
    }

    /**
     * 判断租户当前是否存在任一可在 {@code GET /api/v1/openai/models} 透出的智能路由别名（兼容既有契约）。
     */
    public boolean hasEligibleAutoCandidate(Long tenantId, TenantSnapshot tenant) {
        return !listExposedOpenAiAliases(tenantId, tenant).isEmpty();
    }

    /**
     * 实时计算当前租户应在 {@code GET /api/v1/openai/models} 透出的智能路由别名列表：
     * 租户总开关关闭时返回空；否则按默认组与各自定义组各自的启用开关及实时可调用候选动态拼接。
     */
    public List<String> listExposedOpenAiAliases(Long tenantId, TenantSnapshot tenant) {
        if (tenantId == null || tenant == null || !properties.isEnabled()) {
            return List.of();
        }
        TenantPlanEntitlement entitlement = tenant.entitlement();
        if (!entitlement.smartRoutingEnabled()) {
            return List.of();
        }
        TenantPoliciesSnapshot snapshot = loadTenantPolicies(tenantId);
        RoutePolicyConfig defaultPolicy = snapshot.defaultPolicy();
        // 租户智能路由总开关关闭后，全部 auto 与自定义路由组均不可用。
        if (!defaultPolicy.enabled()) {
            return List.of();
        }
        RouteCandidateCacheReader.CachedCandidatePool pool = cacheReader.loadCandidatePool(tenantId);
        if (pool == null || pool.entries() == null || pool.entries().isEmpty()) {
            return List.of();
        }
        Set<Long> callableIds = new HashSet<>(safeCallableIds(tenantId));
        if (callableIds.isEmpty()) {
            return List.of();
        }

        // 先筛选出所有实时可调用且至少具备 Chat 或 Responses 合法协议的服务，再按默认池/自定义显式池分别判定。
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
            return List.of();
        }

        List<String> exposed = new ArrayList<>();
        if (defaultPolicy.defaultGroupEnabled() && defaultPoolHasRoutable) {
            exposed.addAll(RouteAliasResolver.EXPOSED_ALIASES);
        }
        for (ResolvedCustomGroup group : snapshot.customGroupsByAlias().values()) {
            if (!group.policy().enabled()) {
                continue;
            }
            boolean hasCandidate = group.memberServiceIds().stream().anyMatch(routableServiceIds::contains);
            if (hasCandidate) {
                exposed.add(group.policy().routeAlias());
            }
        }
        return List.copyOf(exposed);
    }

    /** 加载租户全量策略快照（默认策略行 + 按别名排序的自定义命名路由组），兼容仅桩了 {@code loadPolicy} 的旧单测。 */
    public TenantPoliciesSnapshot loadTenantPolicies(Long tenantId) {
        RouteCandidateCacheReader.CachedRoutePolicies cached = cacheReader.loadRoutePolicies(tenantId);
        if (cached == null) {
            // 仅当遗留单测未 stub loadRoutePolicies 时兜底走单行 loadPolicy，生产环境始终返回非空 CachedRoutePolicies。
            LlmRoutePolicyDO fallbackDefault = cacheReader.loadPolicy(tenantId);
            return new TenantPoliciesSnapshot(toPolicyConfig(fallbackDefault), Map.of());
        }
        LlmRoutePolicyDO defaultRow = null;
        List<RouteCandidateCacheReader.CachedRouteGroupEntry> customEntries = new ArrayList<>();
        if (cached.entries() != null) {
            for (RouteCandidateCacheReader.CachedRouteGroupEntry entry : cached.entries()) {
                if (entry == null || entry.policy() == null) {
                    continue;
                }
                String alias = normalizeStoredAlias(entry.policy().getRouteAlias());
                if (RouteAliasResolver.AUTO_ALIAS.equals(alias)) {
                    defaultRow = entry.policy();
                } else if (alias != null) {
                    customEntries.add(entry);
                }
            }
        }
        customEntries.sort(Comparator.comparing(e -> normalizeStoredAlias(e.policy().getRouteAlias())));
        Map<String, ResolvedCustomGroup> customByAlias = new LinkedHashMap<>();
        for (RouteCandidateCacheReader.CachedRouteGroupEntry entry : customEntries) {
            RoutePolicyConfig cfg = toPolicyConfig(entry.policy());
            Set<Long> memberIds = entry.memberServiceIds() == null
                    ? Set.of() : Set.copyOf(entry.memberServiceIds());
            customByAlias.put(cfg.routeAlias(), new ResolvedCustomGroup(cfg, memberIds));
        }
        return new TenantPoliciesSnapshot(toPolicyConfig(defaultRow), java.util.Collections.unmodifiableMap(customByAlias));
    }

    /** 将持久化默认 {@code auto} 策略解析为生效策略值对象（兼容既有调用方）。 */
    public RoutePolicyConfig resolvePolicy(Long tenantId) {
        return loadTenantPolicies(tenantId).defaultPolicy();
    }

    /** 将策略 DO 转换为生效不可变策略快照（无行时付费租户默认启用总开关与默认 auto 组）。 */
    public RoutePolicyConfig toPolicyConfig(LlmRoutePolicyDO row) {
        if (row == null) {
            return RoutePolicyConfig.defaultConfig(properties.isDefaultEnabledForPaidTenants());
        }
        String alias = normalizeStoredAlias(row.getRouteAlias());
        if (alias == null) {
            alias = RouteAliasResolver.AUTO_ALIAS;
        }
        boolean isDefaultRow = RouteAliasResolver.AUTO_ALIAS.equals(alias);
        RouteStrategy strategy = RouteStrategy.parseOrNull(row.getDefaultStrategy());
        if (strategy == null) {
            strategy = RouteStrategy.BALANCED;
        }
        ComplexityTier minQualityTier = parseMinQualityTierOrNull(row.getMinQualityTier());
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
        boolean defaultGroupEnabled = !isDefaultRow || !Integer.valueOf(0).equals(row.getDefaultGroupEnabled());
        boolean shadowModeEnabled = isDefaultRow && Integer.valueOf(1).equals(row.getShadowModeEnabled());
        return new RoutePolicyConfig(
                row.getPolicyId(),
                alias,
                isDefaultRow ? null : row.getDisplayName(),
                isDefaultRow ? null : row.getDescription(),
                Integer.valueOf(1).equals(row.getEnabled()),
                defaultGroupEnabled,
                strategy,
                minQualityTier,
                customWeights,
                !Integer.valueOf(0).equals(row.getSessionStickinessEnabled()),
                ttl,
                attempts,
                unpriced,
                shadowModeEnabled,
                row.getVersion() == null ? 0L : row.getVersion(),
                true);
    }

    /** 解析可选最低能力档位保底（仅接受 {@code L2_MODERATE} / {@code L3_COMPLEX}，其余安全回退为空）。 */
    public static ComplexityTier parseMinQualityTierOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (ComplexityTier.L2_MODERATE.name().equals(normalized)) {
            return ComplexityTier.L2_MODERATE;
        }
        if (ComplexityTier.L3_COMPLEX.name().equals(normalized)) {
            return ComplexityTier.L3_COMPLEX;
        }
        return null;
    }

    private TargetGroupResolution resolveActiveTargetGroup(Long tenantId,
                                                           RouteAliasResolver.ResolvedRouteRequest resolved,
                                                           boolean shadowReadOnly,
                                                           long startNanos) {
        TenantPoliciesSnapshot snapshot = loadTenantPolicies(tenantId);
        RoutePolicyConfig defaultPolicy = snapshot.defaultPolicy();
        // 二级门控：租户智能路由总开关关闭时，默认 auto 与全部自定义命名路由组均不可用。
        if (!defaultPolicy.enabled()) {
            recordDecision("disabled", defaultPolicy.defaultStrategy().name(), "NONE", shadowReadOnly, startNanos);
            throw new ClientException(LlmForwardErrorCodeEnum.SMART_ROUTING_DISABLED);
        }
        // 三级门控：按请求命中的具体路由组校验独立启停开关。
        if (!resolved.isCustomGroup()) {
            if (!defaultPolicy.defaultGroupEnabled()) {
                recordDecision("group_disabled", defaultPolicy.defaultStrategy().name(), "NONE", shadowReadOnly, startNanos);
                throw new ClientException("默认 auto 路由组已停用，请启用默认组或改用已启用的自定义路由组",
                        LlmForwardErrorCodeEnum.ROUTE_GROUP_DISABLED);
            }
            return new TargetGroupResolution(defaultPolicy, null);
        }
        ResolvedCustomGroup custom = snapshot.customGroupsByAlias().get(resolved.targetPolicyAlias());
        if (custom == null) {
            recordDecision("group_not_found", "NONE", "NONE", shadowReadOnly, startNanos);
            throw new ClientException("自定义路由组不存在：" + resolved.targetPolicyAlias(),
                    LlmForwardErrorCodeEnum.ROUTE_GROUP_NOT_FOUND);
        }
        if (!custom.policy().enabled()) {
            recordDecision("group_disabled", custom.policy().defaultStrategy().name(), "NONE", shadowReadOnly, startNanos);
            throw new ClientException("自定义路由组已停用：" + resolved.targetPolicyAlias(),
                    LlmForwardErrorCodeEnum.ROUTE_GROUP_DISABLED);
        }
        return new TargetGroupResolution(custom.policy(), custom.memberServiceIds());
    }

    private EvaluationContext evaluatePool(TenantSnapshot tenant,
                                           RequestProfile requestProfile,
                                           ComplexityAssessment assessment,
                                           RoutePolicyConfig policy,
                                           RouteStrategy effectiveStrategy,
                                           RouteWeights effectiveWeights,
                                           boolean usingCustomWeights,
                                           Set<Long> explicitMemberIds,
                                           StickyLookup stickyLookup,
                                           boolean dynamicMode,
                                           Instant requestStartedAt,
                                           boolean shadowReadOnly,
                                           boolean ignoreApiMaxOutputLimit) {
        RouteCandidateCacheReader.CachedCandidatePool pool = cacheReader.loadCandidatePool(tenant.tenantId());
        if (pool == null || pool.entries() == null || pool.entries().isEmpty()) {
            return EvaluationContext.empty();
        }
        boolean isCustomPool = explicitMemberIds != null;
        if (isCustomPool && explicitMemberIds.isEmpty()) {
            return EvaluationContext.empty();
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
            return EvaluationContext.empty();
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
                    pricingByService.getOrDefault(sid, PricingSnapshot.unpriced()),
                    telemetry.ttftSamples(),
                    telemetry.cooldownReason()));
        }

        // 自定义组显式池跳过全局 participate_in_auto 检查（允许旗舰模型退出默认池但加入专属编码组）。
        HardConstraintFilter.FilterOutcome filterOutcome = hardConstraintFilter.filter(
                descriptors, runtimeByService, requestProfile, assessment,
                entitlement, properties.getContextWindowSafetyRatio(),
                ignoreApiMaxOutputLimit, !isCustomPool);
        if (filterOutcome.qualified().isEmpty()) {
            return new EvaluationContext(List.of(), filterOutcome, StickyMigrationReason.NONE, 0.0D, 0L, false);
        }

        // 先执行无粘性依赖的质量门槛预筛，确保动态粘性中位延迟与高延迟退避仅在同档达标子集内计算（防混编池 L1 拉低中位触发乒乓抖动）。
        MultiObjectiveRouteScorer.QualityGateSelection gateSelection = scorer.selectQualityGate(
                filterOutcome.qualified(),
                runtimeByService,
                profileResolver,
                requestProfile,
                assessment,
                policy.minQualityTier());
        List<RouteCandidateDescriptor> gatePassedDescriptors = gateSelection.passedDescriptors();

        Long candidateStickyId = stickyLookup == null ? null : stickyLookup.candidateStickyId();
        Long scoringStickyId = candidateStickyId;
        double effectiveBonus = properties.getStickinessBonus();
        Long expectedStickyCachedTokensArg = null;
        Long demoteServiceId = null;
        StickyMigrationReason migrationReason = StickyMigrationReason.NONE;
        double poolHealthyMedianMs = 0.0D;
        long expectedStickyCachedTokens = 0L;
        boolean stickyAnchorUnhealthy = false;

        if (dynamicMode) {
            DynamicStickinessPolicy.Config stickyCfg = properties.toDynamicStickinessConfig();
            if (candidateStickyId != null) {
                boolean stickyInQualified = filterOutcome.qualified().stream()
                        .anyMatch(c -> candidateStickyId.equals(c.serviceId()));
                if (!stickyInQualified) {
                    HardConstraintFilter.RejectedCandidate stickyRejection =
                            findRejection(filterOutcome.rejected(), candidateStickyId);
                    boolean inCooldown = stickyRejection != null && "IN_COOLDOWN".equals(stickyRejection.reason());
                    migrationReason = inCooldown ? StickyMigrationReason.COOLDOWN : StickyMigrationReason.UNAVAILABLE;
                    // 仅当锚点已下线/停用/移出组、退出默认 auto 池或运行态故障时才标记为不可用；单轮请求能力/上下文不兼容不得墓碑健康锚点。
                    stickyAnchorUnhealthy = stickyRejection == null
                            || stickyRejection.runtimeOnly()
                            || "OPTED_OUT_OF_AUTO".equals(stickyRejection.reason());
                    scoringStickyId = null;
                    effectiveBonus = 0.0D;
                    expectedStickyCachedTokensArg = 0L;
                    poolHealthyMedianMs = dynamicStickinessPolicy.computePoolHealthyMedianMs(
                            gatePassedDescriptors, runtimeByService, null,
                            requestProfile.stream(), stickyCfg.minLatencySamples());
                } else if (!gateSelection.containsServiceId(candidateStickyId)) {
                    // 单轮任务未通过质量门槛（BELOW_QUALITY_GATE）：锚点模型本身健康，归类为 UNAVAILABLE 迁出但不置 stickyAnchorUnhealthy。
                    migrationReason = StickyMigrationReason.UNAVAILABLE;
                    stickyAnchorUnhealthy = false;
                    scoringStickyId = null;
                    effectiveBonus = 0.0D;
                    expectedStickyCachedTokensArg = 0L;
                    poolHealthyMedianMs = dynamicStickinessPolicy.computePoolHealthyMedianMs(
                            gatePassedDescriptors, runtimeByService, null,
                            requestProfile.stream(), stickyCfg.minLatencySamples());
                } else {
                    DynamicStickinessPolicy.LatencyBackoffEvaluation backoff =
                            dynamicStickinessPolicy.evaluateLatencyBackoff(
                                    candidateStickyId, stickyLookup.anchor(), gatePassedDescriptors,
                                    runtimeByService, requestProfile.stream(), stickyCfg);
                    poolHealthyMedianMs = backoff.peerHealthyMedianMs();
                    if (backoff.triggered()) {
                        migrationReason = backoff.reason();
                        demoteServiceId = candidateStickyId;
                        scoringStickyId = null;
                        effectiveBonus = 0.0D;
                        expectedStickyCachedTokensArg = 0L;
                    } else {
                        CandidateRuntimeSnapshot stickyRuntime = runtimeByService.get(candidateStickyId);
                        DynamicStickinessPolicy.StickinessValuation valuation =
                                dynamicStickinessPolicy.evaluateBonusAndCache(
                                        requestProfile,
                                        stickyRuntime == null ? null : stickyRuntime.pricingSnapshot(),
                                        effectiveStrategy,
                                        usingCustomWeights,
                                        stickyCfg);
                        effectiveBonus = valuation.dynamicBonus();
                        expectedStickyCachedTokens = valuation.expectedCachedTokens();
                        expectedStickyCachedTokensArg = expectedStickyCachedTokens;
                    }
                }
            } else {
                poolHealthyMedianMs = dynamicStickinessPolicy.computePoolHealthyMedianMs(
                        gatePassedDescriptors, runtimeByService, null,
                        requestProfile.stream(), stickyCfg.minLatencySamples());
            }
        }

        MultiObjectiveRouteScorer.ScoringOutcome scoringOutcome = scorer.scoreGatePassed(
                gateSelection,
                requestProfile,
                assessment,
                effectiveWeights,
                policy.unpricedModelPolicy(),
                properties.getTelemetry().getMinLatencySamples(),
                new MultiObjectiveRouteScorer.StickinessScoringContext(
                        scoringStickyId, effectiveBonus, expectedStickyCachedTokensArg, demoteServiceId));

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
                        filterOutcome.qualified(), filterOutcome.runtimeDegraded(), allRejected),
                migrationReason,
                poolHealthyMedianMs,
                expectedStickyCachedTokens,
                stickyAnchorUnhealthy);
    }

    private boolean hasAllowedTextProtocol(RouteCandidateDescriptor desc, TenantPlanEntitlement entitlement) {
        UpstreamProtocol chatProto = desc.protocolFor(ModelOperation.CHAT_COMPLETIONS);
        if (chatProto != null && LlmPlanPolicy.isProtocolAllowed(entitlement, chatProto)) {
            return true;
        }
        UpstreamProtocol respProto = desc.protocolFor(ModelOperation.RESPONSES);
        return respProto != null && LlmPlanPolicy.isProtocolAllowed(entitlement, respProto);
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

    private StickyLookup lookupDynamicStickiness(Long tenantId, Long apiKeyId, String groupSegment,
                                                 SessionIdentity identity, ComplexityTier currentTier) {
        StickyAnchorState anchor = stickinessStore.readDynamicAnchor(tenantId, apiKeyId, groupSegment, identity);
        if (!anchor.hasActiveAnchor()) {
            // FINDING-01: 即使读取到 TOMBSTONE(sid=0, gen=g)，也必须保留 anchor.generation() 传入 RoutingPlan。
            return new StickyLookup(null, false, anchor);
        }
        int prevLevel = anchor.tierLevel() > 0 ? anchor.tierLevel() : currentTier.level();
        if (currentTier.level() - prevLevel >= STICKINESS_BREAK_TIER_DELTA) {
            // 复杂度跃升 >= 2 档时打破本次粘性，但保留原 anchor（含 expectedGen）供成功后 CAS 迁移推进代际。
            return new StickyLookup(null, true, anchor);
        }
        return new StickyLookup(anchor.serviceId(), false, anchor);
    }

    private StickyLookup lookupStaticStickiness(Long tenantId, Long apiKeyId, String groupSegment,
                                                String sessionId, ComplexityTier currentTier) {
        Optional<SessionStickinessStore.StaticAnchor> anchorOpt =
                stickinessStore.readStaticAnchor(tenantId, apiKeyId, groupSegment, sessionId);
        if (anchorOpt.isEmpty()) {
            return StickyLookup.NONE;
        }
        SessionStickinessStore.StaticAnchor anchor = anchorOpt.get();
        int prevLevel = anchor.tierLevel() > 0 ? anchor.tierLevel() : currentTier.level();
        if (currentTier.level() - prevLevel >= STICKINESS_BREAK_TIER_DELTA) {
            return new StickyLookup(null, true, StickyAnchorState.EMPTY);
        }
        return new StickyLookup(anchor.serviceId(), false, StickyAnchorState.EMPTY);
    }

    private String classifyDynamicStickinessResult(StickyLookup lookup,
                                                   EvaluationContext eval,
                                                   boolean stickyHit) {
        if (lookup.brokenByEscalation()) {
            return "broken_escalation";
        }
        if (lookup.candidateStickyId() == null) {
            return "miss";
        }
        if (eval.migrationReason() != StickyMigrationReason.NONE) {
            return eval.migrationReason().stickinessResultTag();
        }
        return stickyHit ? "hit" : "outscored";
    }

    private boolean isDynamicStickinessMode() {
        LlmRoutingProperties.Stickiness cfg = properties.getStickiness();
        return cfg == null || cfg.getMode() == null || cfg.getMode() == LlmRoutingProperties.StickinessMode.DYNAMIC;
    }

    private boolean isResponsesBindingEnabled() {
        LlmRoutingProperties.Stickiness cfg = properties.getStickiness();
        return cfg == null || cfg.isResponsesBindingEnabled();
    }

    private boolean matchesBoundConfig(SessionStickinessStore.ResponsesBinding binding, LlmServiceDO service) {
        if (binding.provider() != null && !binding.provider().isBlank()) {
            String boundProvider = binding.provider().trim().toLowerCase(Locale.ROOT);
            String actualProvider = service.getProvider() == null
                    ? "" : service.getProvider().trim().toLowerCase(Locale.ROOT);
            if (!boundProvider.equals(actualProvider)) {
                return false;
            }
        }
        if (binding.modelName() != null && !binding.modelName().isBlank()) {
            String boundModel = binding.modelName().trim();
            String actualModel = service.getModelName() == null ? "" : service.getModelName().trim();
            if (!Objects.equals(boundModel, actualModel)) {
                return false;
            }
        }
        return true;
    }

    private void recordResponsesBindingIfTerminalValid(Long tenantId,
                                                       Long apiKeyId,
                                                       LlmServiceDO actualService,
                                                       JSONObject responseEnvelope) {
        if (responseEnvelope.get("error") != null) {
            return;
        }
        String status = responseEnvelope.getString("status");
        if (status != null && !"completed".equals(status)) {
            return;
        }
        Object rawId = responseEnvelope.get("id");
        if (!(rawId instanceof String idText)) {
            return;
        }
        String trimmedId = RequestFeatureExtractor.normalizeNativeSessionKey(idText);
        if (trimmedId == null) {
            return;
        }
        if (!stickinessStore.isAvailable()) {
            return;
        }
        long ttl = properties.getStickiness() == null
                ? 43_200L : properties.getStickiness().getResponsesBindingTtlSeconds();
        boolean saved = stickinessStore.saveResponsesBinding(
                tenantId, apiKeyId, trimmedId,
                actualService.getServiceId(), actualService.getProvider(), actualService.getModelName(), ttl);
        recordResponsesBindingMetric("record", saved ? "saved" : "redis_error");
    }

    private static HardConstraintFilter.RejectedCandidate findRejection(
            List<HardConstraintFilter.RejectedCandidate> rejected, Long serviceId) {
        if (rejected == null || serviceId == null) {
            return null;
        }
        for (HardConstraintFilter.RejectedCandidate item : rejected) {
            if (serviceId.equals(item.serviceId())) {
                return item;
            }
        }
        return null;
    }

    private void recordCacheTokenTelemetry(RoutingPlan plan,
                                           LlmServiceDO actualService,
                                           UsageBreakdown usage) {
        MeterRegistry registry = this.meterRegistry;
        if (registry == null || usage == null || !usage.valid()
                || usage.inputTokens() == null || usage.inputTokens() <= 0L) {
            return;
        }
        boolean actualStickyHit = plan.stickyHit() && !plan.candidates().isEmpty()
                && actualService.getServiceId().equals(plan.candidates().getFirst().service().getServiceId());
        String stickyTag = String.valueOf(actualStickyHit);
        registry.counter("verse.llm.routing.cache.input.tokens", "sticky_hit", stickyTag)
                .increment(usage.inputTokens());
        if (usage.cachedInputTokens() != null && usage.cachedInputTokens() > 0L) {
            registry.counter("verse.llm.routing.cache.hit.tokens", "sticky_hit", stickyTag)
                    .increment(usage.cachedInputTokens());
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

    private static String normalizeStoredAlias(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    static String stickyGroupSegment(String routeAlias) {
        String normalized = normalizeStoredAlias(routeAlias);
        if (normalized == null || RouteAliasResolver.AUTO_ALIAS.equals(normalized)) {
            return "default";
        }
        return normalized.startsWith(RouteAliasResolver.AUTO_PREFIX)
                ? normalized.substring(RouteAliasResolver.AUTO_PREFIX.length())
                : normalized;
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

    private void recordStickinessMetric(String source, String result) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null && source != null && result != null) {
            registry.counter("verse.llm.routing.stickiness", "source", source, "result", result).increment();
        }
    }

    private void recordMigrationMetric(String source, String reason, String outcome) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null && source != null && reason != null && outcome != null) {
            registry.counter("verse.llm.routing.stickiness.migration",
                    "source", source, "reason", reason, "outcome", outcome).increment();
        }
    }

    private void recordAnchorWriteMetric(String source, String outcome) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null && source != null && outcome != null) {
            registry.counter("verse.llm.routing.stickiness.anchor.writes",
                    "source", source, "outcome", outcome).increment();
        }
    }

    private void recordResponsesBindingMetric(String action, String outcome) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null && action != null && outcome != null) {
            registry.counter("verse.llm.routing.responses.binding",
                    "action", action, "outcome", outcome).increment();
        }
    }

    private void recordRedisDegraded(String component) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.redis.degraded", "component", component).increment();
        }
    }

    private record StickyLookup(Long candidateStickyId, boolean brokenByEscalation, StickyAnchorState anchor) {
        private static final StickyLookup NONE = new StickyLookup(null, false, StickyAnchorState.EMPTY);
    }

    private record RateHeadroom(double ratio, boolean saturated) {
    }

    private record EvaluationContext(
            List<RoutingPlan.PlannedCandidate> candidates,
            HardConstraintFilter.FilterOutcome filterOutcome,
            StickyMigrationReason migrationReason,
            double poolHealthyMedianLatencyMs,
            long expectedStickyCachedTokens,
            boolean stickyAnchorUnhealthy) {

        private static EvaluationContext empty() {
            return new EvaluationContext(
                    List.of(),
                    new HardConstraintFilter.FilterOutcome(List.of(), List.of(), List.of()),
                    StickyMigrationReason.NONE,
                    0.0D,
                    0L,
                    false);
        }
    }

    private record TargetGroupResolution(
            RoutePolicyConfig policy,
            Set<Long> explicitMemberIds) {
    }

    /** 租户全量策略快照（默认 auto 策略行 + 按别名有序映射的自定义命名路由组）。 */
    public record TenantPoliciesSnapshot(
            /** 默认 auto 策略行快照（承载租户总开关 enabled 与默认组开关 defaultGroupEnabled）。 */
            RoutePolicyConfig defaultPolicy,
            /** 租户已创建的自定义命名路由组（key 为规范化别名 {@code auto:<slug>}）。 */
            Map<String, ResolvedCustomGroup> customGroupsByAlias
    ) {
    }

    /** 解析后的单个自定义命名路由组配置及显式成员服务 ID 集合。 */
    public record ResolvedCustomGroup(
            /** 该自定义路由组策略快照。 */
            RoutePolicyConfig policy,
            /** 显式勾选的模型服务 ID 集合。 */
            Set<Long> memberServiceIds
    ) {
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
            /** 生效目标路由组策略（默认组或指定自定义组）。 */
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
