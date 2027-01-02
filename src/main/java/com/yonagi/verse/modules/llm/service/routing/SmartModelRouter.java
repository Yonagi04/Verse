package com.yonagi.verse.modules.llm.service.routing;

import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.PlaygroundModelParameterPolicy;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.domain.routing.ClassificationInvocationMode;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityClassifier;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.RequestFeatureExtractor;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.RouteWeights;
import com.yonagi.verse.modules.llm.domain.routing.SessionIdentity;
import com.yonagi.verse.modules.llm.domain.routing.TaskDomain;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Verse 智能模型路由核心编排门面（支持默认 {@code auto} 组与自定义命名路由组 {@code auto:<slug>}）。
 *
 * <p>对外保持稳定的数据面与模拟路由契约，内部按单一职责委托至 6 个无环协作者：</p>
 * <ul>
 *     <li>{@link RoutePolicyResolver}：租户策略解析与三级开关门控；</li>
 *     <li>{@link RouteCandidatePoolEvaluator}：多候选池快照加载、硬过滤、质量门槛与多目标评分；</li>
 *     <li>{@link SessionStickinessCoordinator}：多轮软粘性读取、退避衔接与终态 CAS/墓碑提交；</li>
 *     <li>{@link ResponsesBindingRouter}：Responses API {@code previous_response_id} 强绑定快路径与生命周期；</li>
 *     <li>{@link RoutingMetricsRecorder}：8 项 Micrometer 监控指标统一打点。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class SmartModelRouter {

    private final LlmRoutingProperties properties;
    private final RoutePolicyResolver policyResolver;
    private final RequestFeatureExtractor featureExtractor;
    private final ComplexityClassifier complexityClassifier;
    private final RouteCandidatePoolEvaluator poolEvaluator;
    private final SessionStickinessCoordinator stickinessCoordinator;
    private final ResponsesBindingRouter responsesBindingRouter;
    private final RoutingMetricsRecorder metricsRecorder;

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.metricsRecorder.setMeterRegistry(meterRegistry);
        this.stickinessCoordinator.setMeterRegistry(meterRegistry);
    }

    /**
     * 快速无状态预校验（用于非流式请求进入 {@code InFlightRequestCoalescer} 前的 {@code preflight}，不执行选路或查库预算）。
     */
    public void preflightAutoRequest(TenantSnapshot tenant,
                                     ModelOperation operation,
                                     String body,
                                     String rawModel,
                                     RouteRequestOptions options) {
        policyResolver.requireSupportedOperation(operation);
        policyResolver.requireGlobalEnabled();
        policyResolver.requirePlanEntitled(tenant);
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
        policyResolver.requireSupportedOperation(operation);
        policyResolver.requireGlobalEnabled();
        policyResolver.requirePlanEntitled(tenant);
        RouteAliasResolver.ResolvedRouteRequest resolved = RouteAliasResolver.resolve(rawModel, options);
        RoutePolicyResolver.TargetGroupResolution target =
                requireActiveTargetGroup(tenant.tenantId(), resolved, shadowReadOnly, startNanos);
        RoutePolicyConfig policy = target.policy();

        RequestProfile requestProfile = featureExtractor.extract(body, operation);
        SessionIdentity sessionIdentity = SessionIdentity.resolve(requestProfile, resolved.sessionId());

        // Responses API previous_response_id 响应链强绑定直达路径（不受租户软粘性开关控制，严禁跨模型切换）。
        if (!shadowReadOnly && operation == ModelOperation.RESPONSES
                && responsesBindingRouter.isEnabled() && sessionIdentity.isResponsesBinding()) {
            return responsesBindingRouter.planPinned(
                    ctx, tenant, resolved, target, requestProfile, sessionIdentity,
                    () -> classifySafely(requestProfile, ClassificationInvocationMode.PINNED_FAST_PATH),
                    requestStartedAt, startNanos);
        }

        ComplexityAssessment assessment = classifySafely(
                requestProfile,
                shadowReadOnly ? ClassificationInvocationMode.TENANT_SHADOW : ClassificationInvocationMode.LIVE);
        boolean strategyOverridden = resolved.explicitStrategy() != null;
        RouteStrategy effectiveStrategy = strategyOverridden ? resolved.explicitStrategy() : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, strategyOverridden);
        boolean usingCustomWeights = !strategyOverridden && policy.customWeights() != null;

        SessionStickinessCoordinator.StickyLookup stickyLookup = stickinessCoordinator.lookup(
                ctx, tenant.tenantId(), resolved, sessionIdentity, assessment.tier(), policy, shadowReadOnly);

        RouteCandidatePoolEvaluator.PoolEvaluationResult eval = poolEvaluator.evaluate(
                new RouteCandidatePoolEvaluator.PoolEvaluationRequest(
                        tenant, requestProfile, assessment, policy, effectiveStrategy, effectiveWeights,
                        usingCustomWeights, target.explicitMemberIds(), stickyLookup,
                        requestStartedAt, shadowReadOnly, false));

        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (eval.candidates().isEmpty()) {
            metricsRecorder.recordDecision("no_candidate", effectiveStrategy.name(),
                    assessment.tier().name(), shadowReadOnly, startNanos);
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
        boolean stickyHit = stickinessCoordinator.recordPlanOutcome(
                ctx, policy, shadowReadOnly, resolved, sessionIdentity, stickyLookup,
                eval.migrationReason(), topServiceId);
        metricsRecorder.recordDecision("success", effectiveStrategy.name(),
                assessment.tier().name(), shadowReadOnly, startNanos);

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
        policyResolver.requireSupportedOperation(operation);
        policyResolver.requirePlanEntitled(tenant);
        String aliasInput = (rawRouteAlias == null || rawRouteAlias.isBlank())
                ? RouteAliasResolver.AUTO_ALIAS : rawRouteAlias.trim();
        RouteAliasResolver.ResolvedRouteRequest resolved =
                RouteAliasResolver.resolve(aliasInput, RouteRequestOptions.EMPTY);
        RoutePolicyResolver.TargetGroupResolution target =
                policyResolver.resolveForSimulation(tenant.tenantId(), resolved);
        RoutePolicyConfig policy = target.policy();

        RequestProfile requestProfile = featureExtractor.extract(body, operation);
        ComplexityAssessment assessment = classifySafely(requestProfile, ClassificationInvocationMode.DRY_RUN);
        RouteStrategy effectiveExplicit = overrideStrategy != null ? overrideStrategy : resolved.explicitStrategy();
        boolean overridden = effectiveExplicit != null;
        RouteStrategy effectiveStrategy = overridden ? effectiveExplicit : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, overridden);

        RouteCandidatePoolEvaluator.PoolEvaluationResult eval = poolEvaluator.evaluate(
                new RouteCandidatePoolEvaluator.PoolEvaluationRequest(
                        tenant, requestProfile, assessment, policy, effectiveStrategy, effectiveWeights,
                        !overridden && policy.customWeights() != null, target.explicitMemberIds(),
                        SessionStickinessCoordinator.StickyLookup.NONE,
                        requestStartedAt, false, false));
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
        policyResolver.requireGlobalEnabled();
        policyResolver.requirePlanEntitled(tenant);
        RouteAliasResolver.ResolvedRouteRequest resolved =
                RouteAliasResolver.resolve(rawModel, RouteRequestOptions.EMPTY);
        RoutePolicyResolver.TargetGroupResolution target =
                requireActiveTargetGroup(tenant.tenantId(), resolved, false, startNanos);
        RoutePolicyConfig policy = target.policy();

        RequestProfile requestProfile = featureExtractor.extract(body, ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment assessment = classifySafely(requestProfile, ClassificationInvocationMode.LIVE);
        boolean strategyOverridden = resolved.explicitStrategy() != null;
        RouteStrategy effectiveStrategy = strategyOverridden ? resolved.explicitStrategy() : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, strategyOverridden);

        RouteCandidatePoolEvaluator.PoolEvaluationResult eval = poolEvaluator.evaluate(
                new RouteCandidatePoolEvaluator.PoolEvaluationRequest(
                        tenant, requestProfile, assessment, policy, effectiveStrategy, effectiveWeights,
                        !strategyOverridden && policy.customWeights() != null, target.explicitMemberIds(),
                        SessionStickinessCoordinator.StickyLookup.NONE,
                        requestStartedAt, false, true));

        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (eval.candidates().isEmpty()) {
            metricsRecorder.recordDecision("no_candidate", effectiveStrategy.name(),
                    assessment.tier().name(), false, startNanos);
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
        metricsRecorder.recordDecision("success", effectiveStrategy.name(),
                assessment.tier().name(), false, startNanos);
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
                actualCostFen = poolEvaluator.estimateModelCostFen(
                        tenant.tenantId(), actualServiceId,
                        shadowPlan.requestProfile(), shadowPlan.assessment().tier(), requestStartedAt);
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
        stickinessCoordinator.recordStaticStickiness(tenantId, apiKeyId, sessionId, serviceId, tier, policy);
    }

    /**
     * 智能路由终态成功统一回调（严格在预算终态结算与审计发布之后调用，零二次响应 JSON 解析）。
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
            if (operation == ModelOperation.RESPONSES && ctx != null && ctx.getApiKeyId() != null) {
                responsesBindingRouter.recordBindingIfTerminalValid(
                        tenant.tenantId(), ctx.getApiKeyId(), actualService, responseEnvelope);
            }
            stickinessCoordinator.onExecutionSuccess(
                    ctx, tenant, plan, actualService, ttftMs, e2eMs, normalizedUsage);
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
        stickinessCoordinator.onExecutionFailure(ctx, tenant, plan, stickyAnchorUnhealthy);
    }

    /**
     * Responses 强绑定穿透执行遇上游实时 HTTP 404 时，立即清理失效绑定键并打点 {@code upstream_404}。
     */
    public void onPinnedResponsesUpstream404(UserContext ctx, TenantSnapshot tenant, RoutingPlan plan) {
        responsesBindingRouter.onUpstream404(ctx, tenant, plan);
    }

    /** 返回平台配置的默认 429 冷却秒数（供同步穿透遇上游实时 429 返回动态 Retry-After）。 */
    public long defaultRateLimitCooldownSeconds() {
        return responsesBindingRouter.defaultRateLimitCooldownSeconds();
    }

    /** 计算当前自然分钟剩余秒数（恒返回 {@code [1, 60]}，用于模型级限流饱和动态 Retry-After）。 */
    public static long currentMinuteRemainingSeconds(Instant now) {
        return ResponsesBindingRouter.currentMinuteRemainingSeconds(now);
    }

    /** 判断执行期异常是否属于应触发原粘性锚点墓碑失效的健康/鉴权/限流异常。 */
    public static boolean isAnchorInvalidatingFailure(Throwable error) {
        return SessionStickinessCoordinator.isAnchorInvalidatingFailure(error);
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
        if (tenantId == null || tenant == null || !policyResolver.isGlobalEnabled()) {
            return List.of();
        }
        TenantPlanEntitlement entitlement = tenant.entitlement();
        if (!entitlement.smartRoutingEnabled()) {
            return List.of();
        }
        RoutePolicyResolver.TenantPoliciesSnapshot snapshot = policyResolver.loadTenantPolicies(tenantId);
        RoutePolicyConfig defaultPolicy = snapshot.defaultPolicy();
        // 租户智能路由总开关关闭后，全部 auto 与自定义路由组均不可用。
        if (!defaultPolicy.enabled()) {
            return List.of();
        }
        RouteCandidateSnapshotLoader.RoutableTextSummary summary =
                poolEvaluator.resolveRoutableTextSummary(tenantId, entitlement);
        if (summary.isEmpty()) {
            return List.of();
        }

        List<String> exposed = new ArrayList<>();
        if (defaultPolicy.defaultGroupEnabled() && summary.defaultPoolHasRoutable()) {
            exposed.addAll(RouteAliasResolver.EXPOSED_ALIASES);
        }
        for (RoutePolicyResolver.ResolvedCustomGroup group : snapshot.customGroupsByAlias().values()) {
            if (!group.policy().enabled()) {
                continue;
            }
            boolean hasCandidate = group.memberServiceIds().stream()
                    .anyMatch(summary.routableServiceIds()::contains);
            if (hasCandidate) {
                exposed.add(group.policy().routeAlias());
            }
        }
        return List.copyOf(exposed);
    }

    /** 将持久化默认 {@code auto} 策略解析为生效策略值对象（兼容委托至 {@link RoutePolicyResolver}）。 */
    public RoutePolicyConfig resolvePolicy(Long tenantId) {
        return policyResolver.resolvePolicy(tenantId);
    }

    /** 将策略 DO 转换为生效不可变策略快照（兼容委托至 {@link RoutePolicyResolver}）。 */
    public RoutePolicyConfig toPolicyConfig(LlmRoutePolicyDO row) {
        return policyResolver.toPolicyConfig(row);
    }

    /** 解析可选最低能力档位保底（兼容委托至 {@link RoutePolicyResolver}）。 */
    public static ComplexityTier parseMinQualityTierOrNull(String raw) {
        return RoutePolicyResolver.parseMinQualityTierOrNull(raw);
    }

    static String stickyGroupSegment(String routeAlias) {
        return SessionStickinessCoordinator.stickyGroupSegment(routeAlias);
    }

    private RoutePolicyResolver.TargetGroupResolution requireActiveTargetGroup(
            Long tenantId,
            RouteAliasResolver.ResolvedRouteRequest resolved,
            boolean shadowReadOnly,
            long startNanos) {
        RoutePolicyResolver.TargetGroupLookup lookup = policyResolver.resolveTargetGroup(tenantId, resolved);
        if (!lookup.isActive()) {
            metricsRecorder.recordDecision(lookup.metricOutcome(), lookup.metricStrategy(),
                    "NONE", shadowReadOnly, startNanos);
            throw lookup.toRejectionException();
        }
        return lookup.toResolution();
    }

    private ComplexityAssessment classifySafely(RequestProfile profile, ClassificationInvocationMode invocationMode) {
        try {
            return complexityClassifier.classify(
                    profile, properties.getLowConfidenceEscalationThreshold(), invocationMode);
        } catch (RuntimeException e) {
            log.warn("[llm-routing] 复杂度分类器异常，安全降级为 L2_MODERATE", e);
            return new ComplexityAssessment(ComplexityTier.L2_MODERATE,
                    TaskDomain.GENERAL, 40, 0.50D, false);
        }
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
