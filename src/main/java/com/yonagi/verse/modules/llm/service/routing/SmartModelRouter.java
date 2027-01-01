package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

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
        ComplexityAssessment assessment = classifySafely(
                requestProfile, shadowReadOnly ? ClassificationInvocationMode.TENANT_SHADOW : ClassificationInvocationMode.LIVE);
        boolean strategyOverridden = resolved.explicitStrategy() != null;
        RouteStrategy effectiveStrategy = strategyOverridden ? resolved.explicitStrategy() : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, strategyOverridden);

        String stickyGroup = resolved.stickyGroupKey();
        StickyChoice sticky = (!shadowReadOnly && policy.sessionStickinessEnabled()
                && resolved.sessionId() != null && ctx != null && ctx.getApiKeyId() != null)
                ? lookupStickiness(tenant.tenantId(), ctx.getApiKeyId(), stickyGroup, resolved.sessionId(), assessment.tier())
                : StickyChoice.NONE;

        EvaluationContext eval = evaluatePool(
                tenant, requestProfile, assessment, policy, effectiveWeights,
                target.explicitMemberIds(), sticky.serviceId(), requestStartedAt, shadowReadOnly, false);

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
                tenant, requestProfile, assessment, policy, effectiveWeights,
                explicitMemberIds, null, requestStartedAt, false, false);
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
                tenant, requestProfile, assessment, policy, effectiveWeights,
                target.explicitMemberIds(), null, requestStartedAt, false, true);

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
     * 刷新多轮会话粘性映射（按路由组严格隔离 Key，仅在实盘调用成功且开启粘性时调用）。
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
            String key = stickyKey(tenantId, apiKeyId, stickyGroupSegment(policy.routeAlias()), sessionId);
            String value = serviceId + ":" + tier.level();
            stringRedisTemplate.opsForValue().set(key, value, policy.stickinessTtlSeconds(), TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            recordRedisDegraded("stickiness");
            log.debug("[llm-routing] 写入会话粘性失败（不影响主响应）: tenantId={}", tenantId, e);
        }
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
                                           RouteWeights effectiveWeights,
                                           Set<Long> explicitMemberIds,
                                           Long stickyServiceId,
                                           Instant requestStartedAt,
                                           boolean shadowReadOnly,
                                           boolean ignoreApiMaxOutputLimit) {
        RouteCandidateCacheReader.CachedCandidatePool pool = cacheReader.loadCandidatePool(tenant.tenantId());
        if (pool == null || pool.entries() == null || pool.entries().isEmpty()) {
            return new EvaluationContext(List.of(),
                    new HardConstraintFilter.FilterOutcome(List.of(), List.of(), List.of()));
        }
        boolean isCustomPool = explicitMemberIds != null;
        if (isCustomPool && explicitMemberIds.isEmpty()) {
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

        // 自定义组显式池跳过全局 participate_in_auto 检查（允许旗舰模型退出默认池但加入专属编码组）。
        HardConstraintFilter.FilterOutcome filterOutcome = hardConstraintFilter.filter(
                descriptors, runtimeByService, requestProfile, assessment,
                entitlement, properties.getContextWindowSafetyRatio(),
                ignoreApiMaxOutputLimit, !isCustomPool);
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
                properties.getTelemetry().getMinLatencySamples(),
                policy.minQualityTier());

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

    private StickyChoice lookupStickiness(Long tenantId, Long apiKeyId, String groupSegment,
                                          String sessionId, ComplexityTier currentTier) {
        if (stringRedisTemplate == null) {
            return StickyChoice.NONE;
        }
        try {
            String raw = stringRedisTemplate.opsForValue().get(stickyKey(tenantId, apiKeyId, groupSegment, sessionId));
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

    private String stickyKey(Long tenantId, Long apiKeyId, String groupSegment, String sessionId) {
        return RedisKeyConstant.LLM_ROUTING_STICKY_KEY
                + tenantId + ":" + apiKeyId + ":" + groupSegment + ":" + sha256(sessionId);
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
