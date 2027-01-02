package com.yonagi.verse.modules.llm.service;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.AbstractException;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.BudgetInvocationMode;
import com.yonagi.verse.modules.llm.api.ChatMessage;
import com.yonagi.verse.modules.llm.api.CostLimitExceededException;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.InvocationSource;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.PlaygroundAutoStreamResult;
import com.yonagi.verse.modules.llm.api.PlaygroundModelParameterPolicy;
import com.yonagi.verse.modules.llm.api.PlaygroundRouteDecision;
import com.yonagi.verse.modules.llm.api.RouteRateLimitException;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.api.RouteResponseHeaders;
import com.yonagi.verse.modules.llm.api.StreamForwardResult;
import com.yonagi.verse.modules.llm.api.UpstreamCompletionProof;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.infra.config.LlmUpstreamProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.provider.ProviderAdapter;
import com.yonagi.verse.modules.llm.infra.routing.ModelRuntimeMetricsTracker;
import com.yonagi.verse.modules.llm.service.routing.LlmRoutingShadowCoordinator;
import com.yonagi.verse.modules.llm.service.routing.RoutingPlan;
import com.yonagi.verse.modules.llm.service.routing.SmartModelRouter;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import com.yonagi.verse.modules.usage.api.UsageNormalizerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 流式协议族编排器（覆盖 API Key Chat SSE、Playground Chat SSE 与 Responses SSE）。
 */
@Component
@RequiredArgsConstructor
public class LlmStreamForwardOrchestrator {

    private static final Set<String> PLAYGROUND_ALLOWED_PARAMS = Set.of("temperature", "top_p", "max_tokens");

    private final ModelResolver modelResolver;
    private final ProviderAdapter providerAdapter;
    private final LlmServiceMapper llmServiceMapper;
    private final RateLimiter rateLimiter;
    private final CircuitBreaker circuitBreaker;
    private final UsageNormalizerRegistry usageNormalizerRegistry;
    private final InvocationBudgetPort costBudgetService;
    private final LlmUpstreamProperties upstreamProperties;
    private final LlmForwardGuard guard;
    private final LlmUsageAuditPublisher usageAuditPublisher;
    private SmartModelRouter smartModelRouter;
    private ModelRuntimeMetricsTracker metricsTracker;
    private LlmRoutingShadowCoordinator shadowCoordinator;
    private MeterRegistry meterRegistry;

    @Autowired(required = false)
    public void setSmartModelRouter(SmartModelRouter smartModelRouter) {
        this.smartModelRouter = smartModelRouter;
    }

    @Autowired(required = false)
    public void setMetricsTracker(ModelRuntimeMetricsTracker metricsTracker) {
        this.metricsTracker = metricsTracker;
    }

    @Autowired(required = false)
    public void setShadowCoordinator(LlmRoutingShadowCoordinator shadowCoordinator) {
        this.shadowCoordinator = shadowCoordinator;
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public Flux<ServerSentEvent<String>> chatCompletionStream(UserContext ctx, String body,
                                                              String requestId, Instant requestStartedAt) {
        return chatCompletionStreamWithHeaders(ctx, body, RouteRequestOptions.EMPTY,
                requestId, requestStartedAt).stream();
    }

    /** 流式 Chat Completions 转发（支持智能路由序言多候选切换并返回精确路由响应头）。 */
    public StreamForwardResult chatCompletionStreamWithHeaders(UserContext ctx, String body,
                                                               RouteRequestOptions options,
                                                               String requestId, Instant requestStartedAt) {
        // 同步序言：校验/解析/限流/熔断，任一失败抛异常 → controller 转 OpenAI JSON error（响应头未发）
        TenantSnapshot tenant = guard.requireTenant(ctx);
        String model = guard.requireModelAlias(body);
        if (RouteAliasResolver.isReservedAlias(model)) {
            return streamAutoCore(ctx, tenant, ModelOperation.CHAT_COMPLETIONS, body, model,
                    options, requestId, requestStartedAt);
        }
        LlmServiceDO service = modelResolver.resolve(tenant.tenantId(), model);
        return new StreamForwardResult(
                streamChatCore(ctx, tenant, service, body, requestId, requestStartedAt, InvocationSource.API_KEY),
                null);
    }

    public Flux<ServerSentEvent<String>> playgroundChatStream(UserContext ctx, Long serviceId,
                                                              List<ChatMessage> messages,
                                                              Map<String, Object> parameters,
                                                              String requestId, Instant requestStartedAt) {
        if (ctx == null || ctx.getCurrentTenantId() == null || ctx.getUserId() == null
                || ctx.getApiKeyId() != null || serviceId == null || messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("PlayGround 调用参数无效");
        }
        TenantSnapshot tenant = guard.requireActiveTenant(ctx.getCurrentTenantId());
        LlmServiceDO service = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenant.tenantId())
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getStatus, 1)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (service == null) {
            throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_CONFIGURED);
        }
        JSONArray safeMessages = new JSONArray();
        for (ChatMessage message : messages) {
            if (message == null || !("user".equals(message.role()) || "assistant".equals(message.role())
                    || "system".equals(message.role()))
                    || message.content() == null) {
                throw new IllegalArgumentException("PlayGround 消息无效");
            }
            JSONObject safe = new JSONObject();
            safe.put("role", message.role());
            safe.put("content", message.content());
            safeMessages.add(safe);
        }
        JSONObject body = new JSONObject();
        body.put("model", service.getName());
        body.put("messages", safeMessages);
        body.put("stream", true);
        if (parameters == null || !PLAYGROUND_ALLOWED_PARAMS.containsAll(parameters.keySet())) {
            throw new IllegalArgumentException("PlayGround 参数无效");
        }
        // PlayGround 独立校验自己的参数范围，不复用普通 API 的输出限额。
        JSONObject config = new JSONObject();
        if (parameters.containsKey("temperature")) {
            config.put("temperature", parameters.get("temperature"));
        }
        if (parameters.containsKey("top_p")) {
            config.put("topP", parameters.get("top_p"));
        }
        if (parameters.containsKey("max_tokens")) {
            config.put("maxTokens", parameters.get("max_tokens"));
        }
        UpstreamProtocol protocol = modelResolver.protocolFor(service, ModelOperation.CHAT_COMPLETIONS);
        guard.requirePlanAllows(tenant, ModelOperation.CHAT_COMPLETIONS, protocol);
        body.putAll(PlaygroundModelParameterPolicy.parameters(config,
                PlaygroundModelParameterPolicy.capabilities(service.getProviderSettings(), protocol)));
        // 原生适配器有严格字段白名单，不能携带 OpenAI 专用 stream_options。
        if (protocol == null || protocol == UpstreamProtocol.OPENAI_COMPAT
                || protocol == UpstreamProtocol.AZURE_OPENAI_V1
                || protocol == UpstreamProtocol.AZURE_OPENAI_DEPLOYMENT) {
            body.put("stream_options", JSONObject.of("include_usage", true));
        }
        return streamChatCore(ctx, tenant, service, body.toJSONString(), requestId,
                requestStartedAt, InvocationSource.PLAYGROUND);
    }

    /**
     * PlayGround 二期工作台智能路由流式转发：
     * <ol>
     *     <li>调用 {@link SmartModelRouter#planForPlayground}（跳过普通 API {@code max_output_tokens} 限制）；</li>
     *     <li>全池预滤 {@link PlaygroundModelParameterPolicy} 静态参数（含 {@code system} 与 snake_case 转换）与上下文窗口，不消耗 {@code maxFailoverAttempts}；</li>
     *     <li>在兼容候选前 {@code maxFailoverAttempts} 内执行 CB / 模型限流 / 预算 {@code begin} &amp; {@code prepareStream}（全 LLM 超限不调 {@code abandon}）；</li>
     *     <li>返回携带幂等 {@code abandonIfUnsubscribed} 回调与 {@link PlaygroundRouteDecision} 的 {@link PlaygroundAutoStreamResult}。</li>
     * </ol>
     */
    public PlaygroundAutoStreamResult playgroundAutoChatStream(UserContext ctx, String routeAlias,
                                                               List<ChatMessage> messages,
                                                               Map<String, Object> parameters,
                                                               String requestId, Instant requestStartedAt) {
        if (ctx == null || ctx.getCurrentTenantId() == null || ctx.getUserId() == null
                || ctx.getApiKeyId() != null || routeAlias == null || routeAlias.isBlank()
                || messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("PlayGround 智能路由调用参数无效");
        }
        if (smartModelRouter == null) {
            throw new ClientException(LlmForwardErrorCodeEnum.ROUTER_FAILED);
        }
        if (parameters == null || !PLAYGROUND_ALLOWED_PARAMS.containsAll(parameters.keySet())) {
            throw new IllegalArgumentException("PlayGround 参数无效");
        }
        TenantSnapshot tenant = guard.requireActiveTenant(ctx.getCurrentTenantId());

        JSONArray safeMessages = new JSONArray();
        String systemText = null;
        long totalChars = 0L;
        for (ChatMessage message : messages) {
            if (message == null || !("user".equals(message.role()) || "assistant".equals(message.role())
                    || "system".equals(message.role()))
                    || message.content() == null) {
                throw new IllegalArgumentException("PlayGround 消息无效");
            }
            if ("system".equals(message.role()) && !message.content().isBlank()) {
                systemText = message.content();
            }
            totalChars += message.content().length();
            JSONObject safe = new JSONObject();
            safe.put("role", message.role());
            safe.put("content", message.content());
            safeMessages.add(safe);
        }

        // 合成路由特征分析体不带工作台 max_tokens，避免普通 API max_output_tokens 误杀工作台候选。
        JSONObject routingBody = new JSONObject();
        routingBody.put("model", routeAlias);
        routingBody.put("messages", safeMessages);
        routingBody.put("stream", true);

        RoutingPlan plan = smartModelRouter.planForPlayground(
                ctx, tenant, routingBody.toJSONString(), routeAlias, requestStartedAt);

        Map<String, Object> camelConfig = new HashMap<>();
        if (systemText != null) {
            camelConfig.put("system", systemText);
        }
        if (parameters.containsKey("temperature")) {
            camelConfig.put("temperature", parameters.get("temperature"));
        }
        if (parameters.containsKey("top_p")) {
            camelConfig.put("topP", parameters.get("top_p"));
        }
        if (parameters.containsKey("max_tokens")) {
            camelConfig.put("maxTokens", parameters.get("max_tokens"));
        }

        // 全池预滤工作台参数与上下文兼容（不消耗 maxFailoverAttempts 运行态额度）。
        List<CompatiblePlaygroundCandidate> compatible = new ArrayList<>();
        int paramCompatibleCount = 0;
        for (RoutingPlan.PlannedCandidate candidate : plan.candidates()) {
            LlmServiceDO svc = candidate.service();
            UpstreamProtocol protocol = candidate.protocol();
            PlaygroundModelParameterPolicy.ModelCapabilities caps =
                    PlaygroundModelParameterPolicy.capabilities(svc.getProviderSettings(), protocol);
            Map<String, Object> resolvedParams;
            try {
                resolvedParams = PlaygroundModelParameterPolicy.parameters(camelConfig, caps);
            } catch (ClientException incompatible) {
                continue;
            }
            paramCompatibleCount++;
            long resolvedOutput = resolvedParams.get("max_tokens") instanceof Number num ? num.longValue() : 0L;
            if (svc.getContextWindow() != null
                    && (svc.getContextWindow() <= 0L
                    || resolvedOutput > svc.getContextWindow()
                    || totalChars > svc.getContextWindow() - resolvedOutput)) {
                continue;
            }
            compatible.add(new CompatiblePlaygroundCandidate(candidate, resolvedParams));
        }
        if (compatible.isEmpty()) {
            if (paramCompatibleCount > 0) {
                throw PlaygroundModelParameterPolicy.contextLimitException();
            }
            throw PlaygroundModelParameterPolicy.invalidConfigException();
        }
        int staticParamRejected = plan.candidates().size() - compatible.size();

        RateLimitContext tenantKeyCtx = guard.buildRateContext(ctx, tenant, compatible.getFirst().planned().service());
        rateLimiter.checkTenantAndKey(tenantKeyCtx);

        boolean invocationStarted = false;
        boolean abandoned = false;
        int limit = Math.min(compatible.size(), Math.max(1, plan.policy().maxFailoverAttempts()));

        try {
            for (int idx = 0; idx < limit; idx++) {
                CompatiblePlaygroundCandidate entry = compatible.get(idx);
                RoutingPlan.PlannedCandidate planned = entry.planned();
                LlmServiceDO candidate = planned.service();
                UpstreamProtocol protocol = planned.protocol();
                String serviceIdStr = String.valueOf(candidate.getServiceId());
                int attemptIndex = idx + 1;

                if (circuitBreaker.isOpen(serviceIdStr)) {
                    recordFailover("circuit_open");
                    continue;
                }
                RateLimitContext candidateRateCtx = guard.buildRateContext(ctx, tenant, candidate);
                if (!rateLimiter.tryAcquireModel(candidate.getServiceId(),
                        candidateRateCtx.getModelRpm(), candidateRateCtx.getModelTpm())) {
                    recordFailover("rate_limit");
                    continue;
                }

                JSONObject upstreamBody = new JSONObject();
                upstreamBody.put("model", candidate.getName());
                upstreamBody.put("messages", safeMessages);
                upstreamBody.put("stream", true);
                upstreamBody.putAll(entry.resolvedParameters());
                if (protocol == null || protocol == UpstreamProtocol.OPENAI_COMPAT
                        || protocol == UpstreamProtocol.AZURE_OPENAI_V1
                        || protocol == UpstreamProtocol.AZURE_OPENAI_DEPLOYMENT) {
                    upstreamBody.put("stream_options", JSONObject.of("include_usage", true));
                }
                String effectiveBody = upstreamBody.toJSONString();
                ForwardContext forwardContext = guard.buildForwardContext(
                        tenant, candidate, effectiveBody, ModelOperation.CHAT_COMPLETIONS, protocol);

                if (!invocationStarted) {
                    try {
                        costBudgetService.begin(ctx, candidate.getServiceId(), requestId,
                                requestStartedAt, BudgetInvocationMode.STREAM);
                        invocationStarted = true;
                    } catch (CostLimitExceededException e) {
                        if (LlmBlockingExecutionPipeline.isModelOnlyBudgetLimit(e)) {
                            recordFailover("llm_budget");
                            continue;
                        }
                        throw e;
                    }
                }

                try {
                    costBudgetService.prepareStream(ctx, candidate.getServiceId(), requestId);
                } catch (CostLimitExceededException rejected) {
                    if (LlmBlockingExecutionPipeline.isModelOnlyBudgetLimit(rejected)) {
                        recordFailover("llm_budget");
                        continue;
                    }
                    abandoned = true;
                    costBudgetService.noteFailure(requestId, "BUDGET_CHECK", guard.errorCode(rejected));
                    costBudgetService.abandon(ctx, requestId);
                    throw rejected;
                } catch (RuntimeException rejected) {
                    abandoned = true;
                    costBudgetService.noteFailure(requestId, "BUDGET_CHECK", guard.errorCode(rejected));
                    costBudgetService.abandon(ctx, requestId);
                    throw rejected;
                }

                RouteResponseHeaders routeHeaders = plan.headersFor(planned, attemptIndex);
                AtomicBoolean subscribed = new AtomicBoolean();
                Runnable abandonIfUnsubscribed = () -> {
                    if (subscribed.compareAndSet(false, true)) {
                        costBudgetService.abandon(ctx, requestId);
                    }
                };
                Flux<ServerSentEvent<String>> flux = buildChatFlux(
                        ctx, tenant, candidate, candidateRateCtx, forwardContext, effectiveBody,
                        requestId, requestStartedAt, InvocationSource.PLAYGROUND, plan, routeHeaders, subscribed);
                PlaygroundRouteDecision decision = buildPlaygroundDecision(
                        plan, compatible, planned, attemptIndex, plan.rejected().size() + staticParamRejected);
                return new PlaygroundAutoStreamResult(flux, decision, abandonIfUnsubscribed);
            }
        } catch (RuntimeException escaped) {
            if (invocationStarted && !abandoned) {
                abandoned = true;
                costBudgetService.noteFailure(requestId, guard.failureStage(escaped), guard.errorCode(escaped));
                costBudgetService.abandon(ctx, requestId);
            }
            throw escaped;
        }

        if (invocationStarted) {
            costBudgetService.noteFailure(requestId, "DISPATCH", LlmForwardErrorCodeEnum.ROUTER_FAILED.code());
            costBudgetService.abandon(ctx, requestId);
        }
        throw new ClientException("当前租户符合条件的候选模型均暂不可用，请稍后重试",
                LlmForwardErrorCodeEnum.ROUTER_FAILED);
    }

    private PlaygroundRouteDecision buildPlaygroundDecision(RoutingPlan plan,
                                                            List<CompatiblePlaygroundCandidate> compatible,
                                                            RoutingPlan.PlannedCandidate selected,
                                                            int attemptIndex,
                                                            int totalRejectedCount) {
        MultiObjectiveRouteScorer.ScoredCandidate sc = selected.scored();
        LlmServiceDO svc = selected.service();
        List<PlaygroundRouteDecision.CandidateBrief> topBriefs = new ArrayList<>(3);
        boolean selectedIncluded = false;
        int limit = Math.min(3, compatible.size());
        for (int i = 0; i < limit; i++) {
            RoutingPlan.PlannedCandidate item = compatible.get(i).planned();
            boolean isSel = item.service().getServiceId().equals(svc.getServiceId());
            if (isSel) {
                selectedIncluded = true;
            }
            topBriefs.add(new PlaygroundRouteDecision.CandidateBrief(
                    item.service().getServiceId(),
                    item.service().getName(),
                    item.service().getProvider(),
                    item.scored().totalScore(),
                    item.scored().estimatedCostFen(),
                    isSel));
        }
        if (!selectedIncluded) {
            // 运行态 failover 命中第 4/5 候选时保留前 2 名竞争者 + 实际选中项，严守 Top-3 上限。
            if (topBriefs.size() >= 3) {
                topBriefs.remove(topBriefs.size() - 1);
            }
            topBriefs.add(new PlaygroundRouteDecision.CandidateBrief(
                    svc.getServiceId(), svc.getName(), svc.getProvider(),
                    sc.totalScore(), sc.estimatedCostFen(), true));
        }
        ComplexityAssessment assess = plan.assessment();
        ComplexityAssessment.SemanticDiagnostic sem = assess.semantic();
        boolean hasSemanticHit = sem != null && !sem.abstained() && !sem.observedOnly();
        return new PlaygroundRouteDecision(
                plan.requestedModel(),
                plan.effectiveStrategy().name(),
                assess.tier().name(),
                assess.domain().name(),
                assess.confidence(),
                assess.escalated(),
                plan.routeLatencyMs(),
                attemptIndex,
                svc.getServiceId(),
                svc.getName(),
                svc.getProvider(),
                svc.getModelName(),
                sc.capabilityScore(),
                sc.costScore(),
                sc.latencyScore(),
                sc.availabilityScore(),
                sc.totalScore(),
                sc.estimatedCostFen(),
                sc.unpriced(),
                sc.qualityGateRelaxed(),
                totalRejectedCount,
                List.copyOf(topBriefs),
                assess.source().name(),
                assess.classifyLatencyMs(),
                hasSemanticHit ? sem.topSimilarity() : null,
                hasSemanticHit ? sem.matchedAnchorCategory() : null);
    }

    private record CompatiblePlaygroundCandidate(
            RoutingPlan.PlannedCandidate planned,
            Map<String, Object> resolvedParameters) {
    }

    public Flux<ServerSentEvent<String>> responsesStream(UserContext ctx, String body,
                                                         String requestId, Instant requestStartedAt) {
        return responsesStreamWithHeaders(ctx, body, RouteRequestOptions.EMPTY,
                requestId, requestStartedAt).stream();
    }

    /** 流式 Responses 转发（支持智能路由序言多候选切换并返回精确路由响应头）。 */
    public StreamForwardResult responsesStreamWithHeaders(UserContext ctx, String body,
                                                          RouteRequestOptions options,
                                                          String requestId, Instant requestStartedAt) {
        TenantSnapshot tenant = guard.requireTenant(ctx);
        String model = guard.requireModelAlias(body);
        if (RouteAliasResolver.isReservedAlias(model)) {
            return streamAutoCore(ctx, tenant, ModelOperation.RESPONSES, body, model,
                    options, requestId, requestStartedAt);
        }
        LlmServiceDO service = modelResolver.resolve(tenant.tenantId(), model);
        UpstreamProtocol protocol = modelResolver.protocolFor(service, ModelOperation.RESPONSES);
        guard.requirePlanAllows(tenant, ModelOperation.RESPONSES, protocol);
        String requestBody = guard.apiOutputBody(service, body, ModelOperation.RESPONSES);
        RateLimitContext rateCtx = guard.buildRateContext(ctx, tenant, service);
        costBudgetService.check(ctx, service.getServiceId());
        rateLimiter.check(rateCtx);
        String serviceId = String.valueOf(service.getServiceId());
        if (circuitBreaker.isOpen(serviceId)) {
            throw new UpstreamFailureException(LlmForwardErrorCodeEnum.MODEL_CIRCUIT_OPEN.message(),
                    LlmForwardErrorCodeEnum.MODEL_CIRCUIT_OPEN, true, UpstreamExecutionOutcome.NOT_SENT);
        }
        ForwardContext forwardContext = guard.buildForwardContext(
                tenant, service, requestBody, ModelOperation.RESPONSES, protocol);

        costBudgetService.begin(ctx, service.getServiceId(), requestId, requestStartedAt, BudgetInvocationMode.STREAM);
        try {
            costBudgetService.prepareStream(ctx, service.getServiceId(), requestId);
        } catch (RuntimeException rejected) {
            costBudgetService.noteFailure(requestId, "BUDGET_CHECK", guard.errorCode(rejected));
            costBudgetService.abandon(ctx, requestId);
            throw rejected;
        }
        Flux<ServerSentEvent<String>> flux = buildResponsesFlux(
                ctx, tenant, service, rateCtx, forwardContext, requestBody, requestId, requestStartedAt, null, null, false);
        return new StreamForwardResult(flux, null);
    }

    /**
     * 流式智能路由序言多候选选择：在 HTTP 200 响应头写出前完成 CB/模型限流/LLM 预算切换并锁定唯一候选，
     * 严守 {@code InvocationExecutionState} 的 {@code Phase.PREPARING} 状态机（{@code prepareStream} 遇 LLM 预算超限
     * 绝不调用 {@code abandon}，直接尝试下一候选）。
     */
    private StreamForwardResult streamAutoCore(UserContext ctx,
                                               TenantSnapshot tenant,
                                               ModelOperation operation,
                                               String originalBody,
                                               String rawModel,
                                               RouteRequestOptions options,
                                               String requestId,
                                               Instant requestStartedAt) {
        if (smartModelRouter == null) {
            throw new ClientException(LlmForwardErrorCodeEnum.ROUTER_FAILED);
        }
        RoutingPlan plan = smartModelRouter.plan(
                ctx, tenant, operation, originalBody, rawModel, options, requestStartedAt, false);
        RateLimitContext tenantKeyCtx = guard.buildRateContext(ctx, tenant, plan.candidates().getFirst().service());
        rateLimiter.checkTenantAndKey(tenantKeyCtx);

        boolean invocationStarted = false;
        boolean abandoned = false;
        boolean failureNotified = false;
        RuntimeException lastLocalRejection = null;

        Long anchorServiceId = plan.stickyAnchor().hasActiveAnchor() ? plan.stickyAnchor().serviceId() : null;
        boolean stickyAnchorUnhealthy = anchorServiceId != null && plan.stickyAnchorUnhealthy();

        // INV-02: Responses 强绑定模式严禁尝试任何第二候选。
        int limit = plan.pinned()
                ? Math.min(plan.candidates().size(), 1)
                : Math.min(plan.candidates().size(), Math.max(1, plan.policy().maxFailoverAttempts()));

        try {
            for (int idx = 0; idx < limit; idx++) {
                RoutingPlan.PlannedCandidate planned = plan.candidates().get(idx);
                LlmServiceDO candidate = planned.service();
                String serviceIdStr = String.valueOf(candidate.getServiceId());
                int attemptIndex = idx + 1;
                boolean isAnchorCandidate = anchorServiceId != null && anchorServiceId.equals(candidate.getServiceId());

                if (circuitBreaker.isOpen(serviceIdStr)) {
                    if (plan.pinned()) {
                        throw new ClientException("previous_response_id 对应原模型已熔断，请移除 previous_response_id 重建新会话",
                                LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
                    }
                    if (isAnchorCandidate) {
                        stickyAnchorUnhealthy = true;
                    }
                    recordFailover("circuit_open");
                    lastLocalRejection = new UpstreamFailureException(
                            LlmForwardErrorCodeEnum.MODEL_CIRCUIT_OPEN.message(),
                            LlmForwardErrorCodeEnum.MODEL_CIRCUIT_OPEN, true, UpstreamExecutionOutcome.NOT_SENT);
                    continue;
                }
                RateLimitContext candidateRateCtx = guard.buildRateContext(ctx, tenant, candidate);
                if (!rateLimiter.tryAcquireModel(candidate.getServiceId(),
                        candidateRateCtx.getModelRpm(), candidateRateCtx.getModelTpm())) {
                    if (plan.pinned()) {
                        long retryAfter = SmartModelRouter.currentMinuteRemainingSeconds(requestStartedAt);
                        throw new RouteRateLimitException(
                                "previous_response_id 对应原模型本分钟限流配额已满，请在 " + retryAfter + " 秒后重试",
                                LlmForwardErrorCodeEnum.RESPONSE_CHAIN_RATE_LIMITED, retryAfter);
                    }
                    if (isAnchorCandidate) {
                        stickyAnchorUnhealthy = true;
                    }
                    recordFailover("rate_limit");
                    lastLocalRejection = new ClientException(LlmForwardErrorCodeEnum.RATE_LIMIT_EXCEEDED);
                    continue;
                }
                // 先剥离非白名单 prompt_cache_key、校验输出限额并解密密钥；流式审计统一传 originalBody（FINDING-04）。
                String effectiveBody = guard.prepareAutoOutboundBody(candidate, planned.protocol(), originalBody, operation);
                ForwardContext forwardContext = guard.buildForwardContext(
                        tenant, candidate, effectiveBody, operation, planned.protocol());

                if (!invocationStarted) {
                    try {
                        costBudgetService.begin(ctx, candidate.getServiceId(), requestId,
                                requestStartedAt, BudgetInvocationMode.STREAM);
                        invocationStarted = true;
                    } catch (CostLimitExceededException e) {
                        if (LlmBlockingExecutionPipeline.isModelOnlyBudgetLimit(e)) {
                            if (plan.pinned()) {
                                throw new ClientException("previous_response_id 对应原模型预算已达上限，请移除 previous_response_id 重建新会话",
                                        LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
                            }
                            if (isAnchorCandidate) {
                                stickyAnchorUnhealthy = true;
                            }
                            recordFailover("llm_budget");
                            lastLocalRejection = e;
                            continue;
                        }
                        throw e;
                    }
                }

                try {
                    costBudgetService.prepareStream(ctx, candidate.getServiceId(), requestId);
                } catch (CostLimitExceededException rejected) {
                    if (LlmBlockingExecutionPipeline.isModelOnlyBudgetLimit(rejected)) {
                        if (plan.pinned()) {
                            abandoned = true;
                            costBudgetService.noteFailure(requestId, "BUDGET_CHECK", guard.errorCode(rejected));
                            costBudgetService.abandon(ctx, requestId);
                            throw new ClientException("previous_response_id 对应原模型预算已达上限，请移除 previous_response_id 重建新会话",
                                    LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
                        }
                        if (isAnchorCandidate) {
                            stickyAnchorUnhealthy = true;
                        }
                        // 状态仍在 Phase.PREPARING，严禁调 abandon 杀掉 requestId，直接切换下一候选。
                        recordFailover("llm_budget");
                        lastLocalRejection = rejected;
                        continue;
                    }
                    abandoned = true;
                    costBudgetService.noteFailure(requestId, "BUDGET_CHECK", guard.errorCode(rejected));
                    costBudgetService.abandon(ctx, requestId);
                    throw rejected;
                } catch (RuntimeException rejected) {
                    abandoned = true;
                    costBudgetService.noteFailure(requestId, "BUDGET_CHECK", guard.errorCode(rejected));
                    costBudgetService.abandon(ctx, requestId);
                    throw rejected;
                }

                RouteResponseHeaders routeHeaders = plan.headersFor(planned, attemptIndex);
                // FINDING-04: 审计正文固定传入未剥离的 originalBody，出站请求体由 forwardContext.getBody() 承载。
                // 透传序言阶段探测到的 stickyAnchorUnhealthy，防止切备模后备模流期失败遗失原锚点墓碑失效。
                Flux<ServerSentEvent<String>> flux = operation == ModelOperation.RESPONSES
                        ? buildResponsesFlux(ctx, tenant, candidate, candidateRateCtx, forwardContext,
                        originalBody, requestId, requestStartedAt, plan, routeHeaders, stickyAnchorUnhealthy)
                        : buildChatFlux(ctx, tenant, candidate, candidateRateCtx, forwardContext,
                        originalBody, requestId, requestStartedAt, InvocationSource.API_KEY, plan, routeHeaders,
                        new AtomicBoolean(), stickyAnchorUnhealthy);
                return new StreamForwardResult(flux, routeHeaders);
            }
        } catch (RuntimeException escaped) {
            if (invocationStarted && !abandoned) {
                abandoned = true;
                costBudgetService.noteFailure(requestId, guard.failureStage(escaped), guard.errorCode(escaped));
                costBudgetService.abandon(ctx, requestId);
            }
            if (!failureNotified) {
                failureNotified = true;
                notifyAutoFailureSafely(ctx, tenant, plan, stickyAnchorUnhealthy);
            }
            throw escaped;
        }

        if (invocationStarted) {
            String code = lastLocalRejection instanceof AbstractException ae
                    ? ae.getErrorCode() : LlmForwardErrorCodeEnum.ROUTER_FAILED.code();
            costBudgetService.noteFailure(requestId, "DISPATCH", code);
            costBudgetService.abandon(ctx, requestId);
        }
        notifyAutoFailureSafely(ctx, tenant, plan, stickyAnchorUnhealthy);
        throw new ClientException("当前租户符合条件的候选模型均暂不可用，请稍后重试",
                LlmForwardErrorCodeEnum.ROUTER_FAILED);
    }

    private Flux<ServerSentEvent<String>> buildResponsesFlux(UserContext ctx, TenantSnapshot tenant,
                                                             LlmServiceDO service, RateLimitContext rateCtx,
                                                             ForwardContext forwardContext, String requestBody,
                                                             String requestId, Instant requestStartedAt,
                                                             RoutingPlan routingPlan,
                                                             RouteResponseHeaders routeHeaders,
                                                             boolean preambleAnchorUnhealthy) {
        String serviceId = String.valueOf(service.getServiceId());
        AtomicBoolean subscribed = new AtomicBoolean();
        return Flux.defer(() -> {
            if (!subscribed.compareAndSet(false, true)) {
                return Flux.error(new IllegalStateException("stream already subscribed"));
            }
            try {
                costBudgetService.subscribe(requestId);
            } catch (RuntimeException rejected) {
                costBudgetService.abandon(ctx, requestId);
                if (routingPlan != null && !routingPlan.pinned()) {
                    boolean anchorUnhealthy = preambleAnchorUnhealthy || routingPlan.stickyAnchorUnhealthy();
                    notifyAutoFailureSafely(ctx, tenant, routingPlan, anchorUnhealthy);
                }
                return Flux.error(rejected);
            }
            AtomicBoolean firstEvent = new AtomicBoolean();
            AtomicBoolean receivedEvent = new AtomicBoolean();
            AtomicBoolean finalized = new AtomicBoolean();
            AtomicBoolean evidenceRecorded = new AtomicBoolean();
            AtomicReference<Long> attemptId = new AtomicReference<>();
            AtomicLong ttftMs = new AtomicLong(0L);
            ResponsesStreamAccumulator terminal = new ResponsesStreamAccumulator();
            long start = requestStartedAt.toEpochMilli();
            long subscribeStart = System.currentTimeMillis();
            return Flux.defer(() -> {
                        attemptId.set(costBudgetService.recordUpstreamIntent(tenant.tenantId(), requestId,
                                service.getServiceId(), service.getProvider(), ModelOperation.RESPONSES));
                        return finalized.get() ? Flux.empty() : providerAdapter.stream(forwardContext);
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(Duration.ofMillis(upstreamProperties.getStreamIdleTimeoutMs()))
                    .doOnNext(event -> {
                        receivedEvent.set(true);
                        terminal.accept(event.event(), event.data());
                    })
                    .publishOn(Schedulers.boundedElastic())
                    .doOnNext(event -> {
                        ResponsesStreamAccumulator.Snapshot snapshot = terminal.snapshot();
                        if (attemptId.get() != null && "response.completed".equals(event.event())
                                && snapshot.completed() && evidenceRecorded.compareAndSet(false, true)) {
                            costBudgetService.recordUpstreamCompletion(attemptId.get(), requestId,
                                    usageNormalizerRegistry.normalize(service.getProvider(), snapshot.response()));
                        }
                        if (firstEvent.compareAndSet(false, true)) {
                            ttftMs.set(Math.max(1L, System.currentTimeMillis() - subscribeStart));
                            circuitBreaker.recordSuccess(serviceId);
                        }
                    })
                    .doOnComplete(() -> {
                        ResponsesStreamAccumulator.Snapshot snapshot = terminal.snapshot();
                        long e2eMs = Math.max(1L, System.currentTimeMillis() - subscribeStart);
                        // 终态结算与审计必须先于旁路遥测/粘性执行，防止旁路异常跳过预算 finalizing 与落库。
                        UsageBreakdown normalized = finalizeResponsesStreamOnce(finalized, ctx, tenant, service, rateCtx,
                                requestBody, requestId, start, snapshot, snapshot.status(),
                                UpstreamExecutionOutcome.UNKNOWN, attemptId.get(), routeHeaders);
                        if (LlmAuditEvent.STATUS_SUCCESS.equals(snapshot.status())) {
                            recordTelemetrySuccessSafely(service.getServiceId(), ttftMs.get(), e2eMs);
                            recordStickinessOrShadowSafely(ctx, tenant, ModelOperation.RESPONSES,
                                    requestBody, service, requestId, requestStartedAt, routingPlan,
                                    ttftMs.get(), e2eMs, snapshot.response(), normalized);
                        } else if (routingPlan != null && !routingPlan.pinned()) {
                            // FINDING-03: response.failed（STATUS_FAIL）或早断流无终态帧（responseJson == null）触发锚点失效。
                            boolean upstreamStreamFailed = LlmAuditEvent.STATUS_FAIL.equals(snapshot.status())
                                    || snapshot.responseJson() == null;
                            if (upstreamStreamFailed) {
                                boolean anchorHit = routingPlan.stickyAnchor().hasActiveAnchor()
                                        && service.getServiceId().equals(routingPlan.stickyAnchor().serviceId());
                                boolean anchorUnhealthy = preambleAnchorUnhealthy
                                        || anchorHit
                                        || routingPlan.stickyAnchorUnhealthy();
                                notifyAutoFailureSafely(ctx, tenant, routingPlan, anchorUnhealthy);
                            }
                        }
                    })
                    .doOnCancel(() -> finalizeResponsesStreamOnce(finalized, ctx, tenant, service, rateCtx,
                            requestBody, requestId, start, terminal.snapshot(), LlmAuditEvent.STATUS_ABORTED,
                            UpstreamExecutionOutcome.UNKNOWN, attemptId.get(), routeHeaders))
                    .doOnError(error -> {
                        costBudgetService.noteFailure(requestId, "UPSTREAM", guard.errorCode(error));
                        if (!firstEvent.get() && !finalized.get()) {
                            circuitBreaker.recordFailure(serviceId);
                        }
                        recordTelemetryFailureSafely(service.getServiceId(), error);
                        finalizeResponsesStreamOnce(finalized, ctx, tenant, service, rateCtx,
                                requestBody, requestId, start, terminal.snapshot(), LlmAuditEvent.STATUS_FAIL,
                                streamFailureOutcome(error, receivedEvent.get()), attemptId.get(), routeHeaders);
                        if (routingPlan != null) {
                            if (routingPlan.pinned()) {
                                if (error instanceof UpstreamFailureException ufe
                                        && Integer.valueOf(404).equals(ufe.getUpstreamStatus())) {
                                    notifyPinnedUpstream404Safely(ctx, tenant, routingPlan);
                                }
                            } else {
                                boolean anchorHitAndInvalidating = routingPlan.stickyAnchor().hasActiveAnchor()
                                        && service.getServiceId().equals(routingPlan.stickyAnchor().serviceId())
                                        && SmartModelRouter.isAnchorInvalidatingFailure(error);
                                boolean anchorUnhealthy = preambleAnchorUnhealthy
                                        || anchorHitAndInvalidating
                                        || routingPlan.stickyAnchorUnhealthy();
                                notifyAutoFailureSafely(ctx, tenant, routingPlan, anchorUnhealthy);
                            }
                        }
                    });
        });
    }

    private Flux<ServerSentEvent<String>> streamChatCore(UserContext ctx, TenantSnapshot tenant,
                                                         LlmServiceDO service, String body,
                                                         String requestId, Instant requestStartedAt,
                                                         InvocationSource source) {
        modelResolver.requireBinding(service, ModelOperation.CHAT_COMPLETIONS);
        UpstreamProtocol protocol = modelResolver.protocolFor(service, ModelOperation.CHAT_COMPLETIONS);
        guard.requirePlanAllows(tenant, ModelOperation.CHAT_COMPLETIONS, protocol);
        String requestBody = source == InvocationSource.API_KEY
                ? guard.apiOutputBody(service, body, ModelOperation.CHAT_COMPLETIONS) : body;
        RateLimitContext rateCtx = guard.buildRateContext(ctx, tenant, service);
        costBudgetService.check(ctx, service.getServiceId());
        rateLimiter.check(rateCtx);

        String serviceId = String.valueOf(service.getServiceId());
        if (circuitBreaker.isOpen(serviceId)) {
            throw new UpstreamFailureException(LlmForwardErrorCodeEnum.MODEL_CIRCUIT_OPEN.message(),
                    LlmForwardErrorCodeEnum.MODEL_CIRCUIT_OPEN, true, UpstreamExecutionOutcome.NOT_SENT);
        }

        ForwardContext forwardContext = guard.buildForwardContext(
                tenant, service, requestBody, ModelOperation.CHAT_COMPLETIONS, protocol);

        costBudgetService.begin(ctx, service.getServiceId(), requestId, requestStartedAt, BudgetInvocationMode.STREAM);
        try {
            costBudgetService.prepareStream(ctx, service.getServiceId(), requestId);
        } catch (RuntimeException rejected) {
            costBudgetService.noteFailure(requestId, "BUDGET_CHECK", guard.errorCode(rejected));
            costBudgetService.abandon(ctx, requestId);
            throw rejected;
        }
        return buildChatFlux(ctx, tenant, service, rateCtx, forwardContext, requestBody,
                requestId, requestStartedAt, source, null, null);
    }

    private Flux<ServerSentEvent<String>> buildChatFlux(UserContext ctx, TenantSnapshot tenant,
                                                        LlmServiceDO service, RateLimitContext rateCtx,
                                                        ForwardContext forwardContext, String requestBody,
                                                        String requestId, Instant requestStartedAt,
                                                        InvocationSource source, RoutingPlan routingPlan,
                                                        RouteResponseHeaders routeHeaders) {
        return buildChatFlux(ctx, tenant, service, rateCtx, forwardContext, requestBody,
                requestId, requestStartedAt, source, routingPlan, routeHeaders, new AtomicBoolean(), false);
    }

    private Flux<ServerSentEvent<String>> buildChatFlux(UserContext ctx, TenantSnapshot tenant,
                                                        LlmServiceDO service, RateLimitContext rateCtx,
                                                        ForwardContext forwardContext, String requestBody,
                                                        String requestId, Instant requestStartedAt,
                                                        InvocationSource source, RoutingPlan routingPlan,
                                                        RouteResponseHeaders routeHeaders,
                                                        AtomicBoolean subscribed) {
        return buildChatFlux(ctx, tenant, service, rateCtx, forwardContext, requestBody,
                requestId, requestStartedAt, source, routingPlan, routeHeaders, subscribed, false);
    }

    private Flux<ServerSentEvent<String>> buildChatFlux(UserContext ctx, TenantSnapshot tenant,
                                                        LlmServiceDO service, RateLimitContext rateCtx,
                                                        ForwardContext forwardContext, String requestBody,
                                                        String requestId, Instant requestStartedAt,
                                                        InvocationSource source, RoutingPlan routingPlan,
                                                        RouteResponseHeaders routeHeaders,
                                                        AtomicBoolean subscribed,
                                                        boolean preambleAnchorUnhealthy) {
        String serviceId = String.valueOf(service.getServiceId());
        boolean auditEnabled = Integer.valueOf(1).equals(tenant.auditEnabled())
                && tenant.entitlement().auditEnabled();
        // API 许可只能消费一次，避免冷 Flux 二次订阅重复执行上游或复用到已 abandon 的占位。
        return Flux.defer(() -> {
            if (!subscribed.compareAndSet(false, true)) {
                return Flux.error(new IllegalStateException("stream already subscribed"));
            }
            try {
                costBudgetService.subscribe(requestId);
            } catch (RuntimeException rejected) {
                costBudgetService.abandon(ctx, requestId);
                if (source == InvocationSource.API_KEY && routingPlan != null && !routingPlan.pinned()) {
                    boolean anchorUnhealthy = preambleAnchorUnhealthy || routingPlan.stickyAnchorUnhealthy();
                    notifyAutoFailureSafely(ctx, tenant, routingPlan, anchorUnhealthy);
                }
                return Flux.error(rejected);
            }
            long start = requestStartedAt.toEpochMilli();
            long subscribeStart = System.currentTimeMillis();
            AtomicBoolean firstChunk = new AtomicBoolean(false);
            AtomicBoolean finalized = new AtomicBoolean(false);
            AtomicBoolean evidenceRecorded = new AtomicBoolean();
            AtomicReference<Long> attemptId = new AtomicReference<>();
            AtomicLong ttftMs = new AtomicLong(0L);
            StreamResponseAccumulator accumulator = new StreamResponseAccumulator(auditEnabled);

            return Flux.defer(() -> {
                        attemptId.set(costBudgetService.recordUpstreamIntent(tenant.tenantId(), requestId,
                                service.getServiceId(), service.getProvider(), ModelOperation.CHAT_COMPLETIONS));
                        return finalized.get() ? Flux.empty() : providerAdapter.stream(forwardContext);
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(Duration.ofMillis(upstreamProperties.getStreamIdleTimeoutMs()))
                    // 先保存收到的证据，再异步交付，取消不能丢掉 publishOn 队列内的终态用量。
                    .doOnNext(sse -> accumulator.accept(sse.event(), sse.data()))
                    .concatWith(Flux.defer(() -> accumulator.protocolEnded()
                            ? Flux.empty() : Flux.error(UpstreamErrors.incompleteStream())))
                    .publishOn(Schedulers.boundedElastic())
                    .doOnNext(sse -> {
                        if (attemptId.get() != null && accumulator.completed()
                                && evidenceRecorded.compareAndSet(false, true)) {
                            costBudgetService.recordUpstreamCompletion(attemptId.get(), requestId,
                                    usageNormalizerRegistry.normalize(service.getProvider(),
                                            accumulator.snapshot().envelope()));
                        }
                        if (firstChunk.compareAndSet(false, true)) {
                            ttftMs.set(Math.max(1L, System.currentTimeMillis() - subscribeStart));
                            circuitBreaker.recordSuccess(serviceId);
                        }
                    })
                    .doOnComplete(() -> {
                        long e2eMs = Math.max(1L, System.currentTimeMillis() - subscribeStart);
                        // 终态结算与审计必须先于旁路遥测/粘性执行，防止旁路异常跳过预算 finalizing 与落库。
                        UsageBreakdown normalized = finalizeStreamOnce(finalized, ctx, tenant, service, rateCtx,
                                requestBody, requestId, start, accumulator,
                                accumulator.failed() ? LlmAuditEvent.STATUS_FAIL : LlmAuditEvent.STATUS_SUCCESS,
                                accumulator.failed() ? LlmForwardErrorCodeEnum.FORWARD_FAILED.code() : null, source,
                                UpstreamExecutionOutcome.UNKNOWN, attemptId.get(), routeHeaders);
                        if (!accumulator.failed()) {
                            recordTelemetrySuccessSafely(service.getServiceId(), ttftMs.get(), e2eMs);
                            if (source == InvocationSource.API_KEY) {
                                recordStickinessOrShadowSafely(ctx, tenant, ModelOperation.CHAT_COMPLETIONS,
                                        requestBody, service, requestId, requestStartedAt, routingPlan,
                                        ttftMs.get(), e2eMs, null, normalized);
                            }
                        } else if (source == InvocationSource.API_KEY && routingPlan != null && !routingPlan.pinned()) {
                            // FINDING-03: Chat 流式内嵌 error 帧落入 doOnComplete 同样触发锚点失效。
                            boolean anchorHit = routingPlan.stickyAnchor().hasActiveAnchor()
                                    && service.getServiceId().equals(routingPlan.stickyAnchor().serviceId());
                            boolean anchorUnhealthy = preambleAnchorUnhealthy
                                    || anchorHit
                                    || routingPlan.stickyAnchorUnhealthy();
                            notifyAutoFailureSafely(ctx, tenant, routingPlan, anchorUnhealthy);
                        }
                    })
                    .doOnCancel(() -> finalizeStreamOnce(finalized, ctx, tenant, service, rateCtx, requestBody,
                            requestId, start, accumulator, LlmAuditEvent.STATUS_ABORTED, null, source,
                            UpstreamExecutionOutcome.UNKNOWN, attemptId.get(), routeHeaders))
                    .doOnError(e -> {
                        if (!firstChunk.get() && !finalized.get()) {
                            circuitBreaker.recordFailure(serviceId);
                        }
                        recordTelemetryFailureSafely(service.getServiceId(), e);
                        finalizeStreamOnce(finalized, ctx, tenant, service, rateCtx, requestBody, requestId,
                                start, accumulator, LlmAuditEvent.STATUS_FAIL, guard.errorCode(e), source,
                                streamFailureOutcome(e, firstChunk.get()), attemptId.get(), routeHeaders);
                        if (source == InvocationSource.API_KEY && routingPlan != null && !routingPlan.pinned()) {
                            boolean anchorHitAndInvalidating = routingPlan.stickyAnchor().hasActiveAnchor()
                                    && service.getServiceId().equals(routingPlan.stickyAnchor().serviceId())
                                    && SmartModelRouter.isAnchorInvalidatingFailure(e);
                            boolean anchorUnhealthy = preambleAnchorUnhealthy
                                    || anchorHitAndInvalidating
                                    || routingPlan.stickyAnchorUnhealthy();
                            notifyAutoFailureSafely(ctx, tenant, routingPlan, anchorUnhealthy);
                        }
                    });
        });
    }

    private UsageBreakdown finalizeStreamOnce(AtomicBoolean finalized, UserContext ctx, TenantSnapshot tenant,
                                              LlmServiceDO service, RateLimitContext rateCtx, String body,
                                              String requestId, long start, StreamResponseAccumulator accumulator,
                                              String status, String errorCode, InvocationSource source,
                                              UpstreamExecutionOutcome outcome, Long attemptId,
                                              RouteResponseHeaders routeHeaders) {
        if (finalized.compareAndSet(false, true)) {
            costBudgetService.finalizing(requestId);
            return finalizeStream(ctx, tenant, service, rateCtx, body, requestId, start, accumulator,
                    status, errorCode, source, outcome, attemptId, routeHeaders);
        }
        return null;
    }

    private UsageBreakdown finalizeStream(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                          RateLimitContext rateCtx, String body, String requestId,
                                          long start, StreamResponseAccumulator accumulator,
                                          String status, String errorCode, InvocationSource source,
                                          UpstreamExecutionOutcome outcome, Long attemptId,
                                          RouteResponseHeaders routeHeaders) {
        if (!LlmAuditEvent.STATUS_SUCCESS.equals(status)) {
            costBudgetService.noteFailure(requestId, "UPSTREAM",
                    errorCode == null ? LlmForwardErrorCodeEnum.FORWARD_FAILED.code() : errorCode);
        }
        StreamResponseAccumulator.Snapshot snapshot = accumulator.snapshot();
        JSONObject responseEnvelope = snapshot.envelope();
        JSONObject usage = snapshot.usage();
        String response = snapshot.response();
        UpstreamExecutionOutcome resolvedOutcome = outcome;
        if (snapshot.completed()) {
            resolvedOutcome = UpstreamExecutionOutcome.COMPLETED;
        } else if (snapshot.receivedEvent() || outcome == UpstreamExecutionOutcome.COMPLETED) {
            resolvedOutcome = UpstreamExecutionOutcome.UNKNOWN;
        }
        UsageBreakdown normalized = usageNormalizerRegistry.normalize(service.getProvider(), responseEnvelope);
        int totalTokens = guard.safeTokenCount(normalized.totalTokens());
        guard.settleRateLimitSafely(rateCtx, totalTokens);
        String usageSource = !normalized.valid()
                ? TokenUsageEvent.SOURCE_UNKNOWN
                : resolvedOutcome == UpstreamExecutionOutcome.COMPLETED
                ? TokenUsageEvent.SOURCE_EXACT
                : TokenUsageEvent.SOURCE_ESTIMATED;
        UpstreamCompletionProof proof = snapshot.completed() && attemptId != null
                ? UpstreamCompletionProof.capture(attemptId, requestId, service.getServiceId(),
                ModelOperation.CHAT_COMPLETIONS, normalized) : null;
        usageAuditPublisher.publishTokenUsage(ctx, tenant.tenantId(), service, responseEnvelope, requestId, status,
                usageSource, start, ModelOperation.CHAT_COMPLETIONS, source, resolvedOutcome, proof, routeHeaders);
        usageAuditPublisher.publishAuditStream(ctx, tenant, service, body, response, requestId, start, usage, status,
                errorCode, source, routeHeaders);
        return normalized;
    }

    private UsageBreakdown finalizeResponsesStreamOnce(AtomicBoolean finalized, UserContext ctx, TenantSnapshot tenant,
                                                       LlmServiceDO service, RateLimitContext rateCtx,
                                                       String body, String requestId, long start,
                                                       ResponsesStreamAccumulator.Snapshot snapshot, String status,
                                                       UpstreamExecutionOutcome outcome, Long attemptId,
                                                       RouteResponseHeaders routeHeaders) {
        if (!finalized.compareAndSet(false, true)) {
            return null;
        }
        if (!LlmAuditEvent.STATUS_SUCCESS.equals(status)) {
            costBudgetService.noteFailure(requestId, "UPSTREAM", LlmForwardErrorCodeEnum.FORWARD_FAILED.code());
        }
        costBudgetService.finalizing(requestId);
        JSONObject response = snapshot.response();
        UsageBreakdown normalized = usageNormalizerRegistry.normalize(service.getProvider(), response);
        guard.settleRateLimitSafely(rateCtx, guard.safeTokenCount(normalized.totalTokens()));
        UpstreamExecutionOutcome resolvedOutcome = response != null ? UpstreamExecutionOutcome.COMPLETED : outcome;
        String source = !normalized.valid() ? TokenUsageEvent.SOURCE_UNKNOWN : TokenUsageEvent.SOURCE_EXACT;
        UpstreamCompletionProof proof = snapshot.completed() && attemptId != null
                ? UpstreamCompletionProof.capture(attemptId, requestId, service.getServiceId(),
                ModelOperation.RESPONSES, normalized) : null;
        usageAuditPublisher.publishTokenUsage(ctx, tenant.tenantId(), service, response, requestId, status,
                source, start, ModelOperation.RESPONSES, InvocationSource.API_KEY, resolvedOutcome, proof, routeHeaders);
        usageAuditPublisher.publishAudit(ctx, tenant, service, body, response == null ? null : response.toJSONString(),
                requestId, start, status, null, ModelOperation.RESPONSES, routeHeaders);
        return normalized;
    }

    private void recordStickinessOrShadowSafely(UserContext ctx, TenantSnapshot tenant, ModelOperation operation,
                                                String body, LlmServiceDO service, String requestId,
                                                Instant requestStartedAt, RoutingPlan routingPlan,
                                                long ttftMs, long e2eMs,
                                                JSONObject responseEnvelope, UsageBreakdown normalizedUsage) {
        try {
            if (routingPlan != null && smartModelRouter != null) {
                smartModelRouter.onAutoExecutionSuccess(
                        ctx, tenant, routingPlan, service, operation,
                        ttftMs, e2eMs, responseEnvelope, normalizedUsage);
            } else if (routingPlan == null && shadowCoordinator != null) {
                shadowCoordinator.maybeSubmitShadow(ctx, tenant, operation, body,
                        service.getServiceId(), service.getName(), requestId, requestStartedAt);
            }
        } catch (RuntimeException ignored) {
            // 会话粘性与影子评估均属非关键旁路，异常绝不影响主响应与终态结算。
        }
    }

    private void notifyAutoFailureSafely(UserContext ctx, TenantSnapshot tenant,
                                         RoutingPlan routingPlan, boolean stickyAnchorUnhealthy) {
        if (smartModelRouter == null || routingPlan == null) {
            return;
        }
        try {
            smartModelRouter.onAutoExecutionFailure(ctx, tenant, routingPlan, stickyAnchorUnhealthy);
        } catch (RuntimeException ignored) {
            // 锚点失效属非关键旁路，异常绝不影响失败主流程。
        }
    }

    private void notifyPinnedUpstream404Safely(UserContext ctx, TenantSnapshot tenant, RoutingPlan routingPlan) {
        if (smartModelRouter == null || routingPlan == null) {
            return;
        }
        try {
            smartModelRouter.onPinnedResponsesUpstream404(ctx, tenant, routingPlan);
        } catch (RuntimeException ignored) {
            // 绑定清理属非关键旁路，异常绝不影响失败主流程。
        }
    }

    private void recordTelemetrySuccessSafely(Long serviceId, long ttftMs, long e2eMs) {
        if (metricsTracker == null) {
            return;
        }
        try {
            metricsTracker.recordSuccess(serviceId, ttftMs, e2eMs);
        } catch (RuntimeException ignored) {
            // 遥测采集异常不得中断流终态收尾。
        }
    }

    private void recordTelemetryFailureSafely(Long serviceId, Throwable error) {
        if (metricsTracker == null || error == null) {
            return;
        }
        try {
            if (error instanceof UpstreamFailureException ufe) {
                metricsTracker.recordFailure(serviceId, ufe);
            } else if (error instanceof TimeoutException) {
                // Reactor 流式空闲超时发出 TimeoutException，需折算为上游健康超时失败以触发降权与连续超时冷却。
                metricsTracker.recordFailure(serviceId, UpstreamErrors.timeout());
            }
        } catch (RuntimeException ignored) {
            // 遥测采集异常不得中断流终态收尾。
        }
    }

    private void recordFailover(String reason) {
        if (meterRegistry != null) {
            meterRegistry.counter("verse.llm.routing.failover", "reason", reason).increment();
        }
    }

    private UpstreamExecutionOutcome streamFailureOutcome(Throwable error, boolean receivedEvent) {
        if (!receivedEvent && error instanceof UpstreamFailureException failure) {
            return failure.getExecutionOutcome();
        }
        return UpstreamExecutionOutcome.UNKNOWN;
    }
}
