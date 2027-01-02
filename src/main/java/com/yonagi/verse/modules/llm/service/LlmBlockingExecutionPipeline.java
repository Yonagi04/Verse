package com.yonagi.verse.modules.llm.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.AbstractException;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.CostBudgetUnavailableException;
import com.yonagi.verse.modules.llm.api.CostLimitExceededException;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.RouteRateLimitException;
import com.yonagi.verse.modules.llm.api.RouteResponseHeaders;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.FallbackExecutor;
import com.yonagi.verse.modules.llm.domain.LlmPlanPolicy;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.infra.config.LlmUpstreamProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.provider.ProviderAdapter;
import com.yonagi.verse.modules.llm.infra.resilience.Resilience4jTimeLimiter;
import com.yonagi.verse.modules.llm.infra.routing.ModelRuntimeMetricsTracker;
import com.yonagi.verse.modules.llm.service.routing.RoutingPlan;
import com.yonagi.verse.modules.llm.service.routing.SmartModelRouter;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.UsageNormalizerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 同步阻塞转发韧性执行管道：负责预算检查、限流、熔断、同模型安全重试、限时并发控制、
 * 备用模型降级切换以及主/备模型精准失败归因。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LlmBlockingExecutionPipeline {

    /**
     * 阻塞执行结果，携带实际完成本次转发的服务与限流上下文以保证主/备模型精准结算与审计。
     *
     * @param actualService 实际提供响应的主或备用服务
     * @param actualRateCtx 实际服务的限流上下文
     * @param response 上游原始响应 JSON
     */
    public record BlockingExecutionResult(
            /** 实际提供响应的主或备用模型服务。 */
            LlmServiceDO actualService,
            /** 实际服务的限流上下文。 */
            RateLimitContext actualRateCtx,
            /** 上游响应正文。 */
            String response
    ) {
    }

    /**
     * 智能路由多候选同步执行结果（额外携带实际命中候选序号、精确路由响应头与端到端耗时）。
     */
    public record AutoBlockingExecutionResult(
            /** 实际提供响应的模型服务。 */
            LlmServiceDO actualService,
            /** 实际服务的限流上下文。 */
            RateLimitContext actualRateCtx,
            /** 上游响应正文。 */
            String response,
            /** 命中候选序号（从 1 开始）。 */
            int attemptIndex,
            /** 对应实际执行模型的精确路由响应头。 */
            RouteResponseHeaders routeHeaders,
            /** 本次上游端到端耗时（毫秒，供响应后自适应慢判定复用）。 */
            long e2eMs
    ) {
        /** 兼容既有 5 参构造器。 */
        public AutoBlockingExecutionResult(LlmServiceDO actualService,
                                           RateLimitContext actualRateCtx,
                                           String response,
                                           int attemptIndex,
                                           RouteResponseHeaders routeHeaders) {
            this(actualService, actualRateCtx, response, attemptIndex, routeHeaders, 0L);
        }
    }

    private final ModelResolver modelResolver;
    private final ProviderAdapter providerAdapter;
    private final RateLimiter rateLimiter;
    private final CircuitBreaker circuitBreaker;
    private final FallbackExecutor fallbackExecutor;
    private final Resilience4jTimeLimiter timeLimiter;
    private final UsageNormalizerRegistry usageNormalizerRegistry;
    private final InvocationBudgetPort costBudgetService;
    private final LlmUpstreamProperties upstreamProperties;
    private final LlmForwardGuard guard;
    private final LlmUsageAuditPublisher usageAuditPublisher;
    private ModelRuntimeMetricsTracker metricsTracker;
    private MeterRegistry meterRegistry;
    private SmartModelRouter smartModelRouter;

    @Autowired(required = false)
    public void setMetricsTracker(ModelRuntimeMetricsTracker metricsTracker) {
        this.metricsTracker = metricsTracker;
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @Autowired(required = false)
    public void setSmartModelRouter(SmartModelRouter smartModelRouter) {
        this.smartModelRouter = smartModelRouter;
    }

    /**
     * 执行主模型并在满足安全重试与租户/能力校验时降级至备用模型，返回实际完成调用的归因结果。
     */
    public BlockingExecutionResult executeWithFallback(UserContext ctx, TenantSnapshot tenant,
                                                       LlmServiceDO primary, RateLimitContext primaryCtx,
                                                       String body, ModelOperation operation,
                                                       String requestId, long start) {
        Long tenantId = tenant.tenantId();
        LlmServiceDO actualService = primary;
        RateLimitContext actualCtx = primaryCtx;
        String response;
        try {
            response = forwardWithResilience(tenant, primary, primaryCtx, body, operation, ctx, requestId);
        } catch (UpstreamFailureException e) {
            if (!UpstreamRetryPolicy.canRetry(operation, e)
                    || costBudgetService.blocksAmbiguousRetry(e.getExecutionOutcome())) {
                usageAuditPublisher.publishFailureUsage(ctx, tenant, primary, requestId, start, operation, e);
                usageAuditPublisher.publishAudit(ctx, tenant, primary, body, null, requestId, start,
                        LlmAuditEvent.STATUS_FAIL, e.getErrorCode(), operation);
                throw e;
            }
            // 主模型可重试失败/熔断打开 → 仅当当前方案支持 Fallback 时才降级到备用模型
            LlmServiceDO fallbackService = resolveValidFallback(tenant, primary, tenantId, operation);
            if (fallbackService == null) {
                usageAuditPublisher.publishFailureUsage(ctx, tenant, primary, requestId, start, operation, e);
                usageAuditPublisher.publishAudit(ctx, tenant, primary, body, null, requestId, start,
                        LlmAuditEvent.STATUS_FAIL, e.getErrorCode(), operation);
                throw e;
            }
            log.warn("[llm-forward] 主模型转发失败，降级到备用模型: primary={}, fallback={}, reason={}",
                    primary.getServiceId(), fallbackService.getServiceId(), e.getMessage());
            actualService = fallbackService;
            actualCtx = guard.buildRateContext(ctx, tenant, fallbackService);
            try {
                // 备用模型走完整韧性流程（限流 + 熔断 + 转发）
                response = forwardWithResilience(tenant, fallbackService, actualCtx, body, operation, ctx, requestId);
            } catch (UpstreamFailureException e2) {
                log.warn("[llm-forward] 备用模型转发失败: fallback={}, reason={}",
                        fallbackService.getServiceId(), e2.getMessage());
                usageAuditPublisher.publishFailureUsage(ctx, tenant, fallbackService, requestId, start, operation, e2);
                usageAuditPublisher.publishAudit(ctx, tenant, fallbackService, body, null, requestId, start,
                        LlmAuditEvent.STATUS_FAIL, e2.getErrorCode(), operation);
                throw e2;
            } catch (ClientException e2) {
                costBudgetService.noteFailure(requestId, guard.failureStage(e2), e2.getErrorCode());
                usageAuditPublisher.settleRejectedAttempt(ctx, tenant, fallbackService, requestId, start, operation);
                usageAuditPublisher.publishAudit(ctx, tenant, fallbackService, body, null, requestId, start,
                        LlmAuditEvent.STATUS_FAIL, e2.getErrorCode(), operation);
                throw e2;
            } catch (CostBudgetUnavailableException e2) {
                costBudgetService.noteFailure(requestId, "BUDGET_CHECK", e2.getErrorCode());
                usageAuditPublisher.settleRejectedAttempt(ctx, tenant, fallbackService, requestId, start, operation);
                throw e2;
            } catch (RuntimeException e2) {
                costBudgetService.noteFailure(requestId,
                        costBudgetService.hasUpstream(requestId) ? "UPSTREAM" : "DISPATCH", guard.errorCode(e2));
                usageAuditPublisher.settleRejectedAttempt(ctx, tenant, fallbackService, requestId, start, operation);
                throw e2;
            }
        } catch (CostBudgetUnavailableException e) {
            costBudgetService.noteFailure(requestId, guard.failureStage(e), e.getErrorCode());
            usageAuditPublisher.settleRejectedAttempt(ctx, tenant, actualService, requestId, start, operation);
            throw e;
        } catch (ClientException e) {
            costBudgetService.noteFailure(requestId, guard.failureStage(e), e.getErrorCode());
            usageAuditPublisher.settleRejectedAttempt(ctx, tenant, actualService, requestId, start, operation);
            throw e;
        } catch (RuntimeException e) {
            costBudgetService.noteFailure(requestId,
                    costBudgetService.hasUpstream(requestId) ? "UPSTREAM" : "DISPATCH", guard.errorCode(e));
            usageAuditPublisher.settleRejectedAttempt(ctx, tenant, actualService, requestId, start, operation);
            throw e;
        }
        return new BlockingExecutionResult(actualService, actualCtx, response);
    }

    /**
     * 智能路由同步多候选安全执行器：租户与 Key RPM 仅扣减 1 次，逐候选执行模型级限流/预算与上游安全切换，
     * 严守 {@code InvocationExecutionState} 状态机与防重复扣费不变量。
     */
    public AutoBlockingExecutionResult executeAutoCandidates(UserContext ctx,
                                                             TenantSnapshot tenant,
                                                             RoutingPlan plan,
                                                             String originalBody,
                                                             ModelOperation operation,
                                                             String requestId,
                                                             Instant requestStartedAt) {
        long start = requestStartedAt.toEpochMilli();
        RoutingPlan.PlannedCandidate firstCandidate = plan.candidates().getFirst();
        RateLimitContext tenantKeyCtx = guard.buildRateContext(ctx, tenant, firstCandidate.service());
        // 租户与 API Key 维度全局只扣减 1 次，禁止在候选切换循环内重复扣减。
        rateLimiter.checkTenantAndKey(tenantKeyCtx);

        boolean invocationStarted = false;
        boolean terminalHandled = false;
        boolean failureNotified = false;
        LlmServiceDO currentCandidate = null;
        RoutingPlan.PlannedCandidate currentPlanned = null;
        int currentAttemptIndex = 0;
        LlmServiceDO lastUpstreamService = null;
        RoutingPlan.PlannedCandidate lastUpstreamPlanned = null;
        int lastUpstreamAttemptIndex = 0;
        UpstreamFailureException lastUpstreamFailure = null;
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
                currentCandidate = candidate;
                currentPlanned = planned;
                int attemptIndex = idx + 1;
                currentAttemptIndex = attemptIndex;
                String serviceIdStr = String.valueOf(candidate.getServiceId());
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
                // 每候选基于原始请求体独立剥离非白名单 prompt_cache_key、校验输出上限并解密凭证，保留 originalBody 供审计。
                String effectiveBody = guard.prepareAutoOutboundBody(candidate, planned.protocol(), originalBody, operation);
                ForwardContext forwardContext = guard.buildForwardContext(
                        tenant, candidate, effectiveBody, operation, planned.protocol());

                if (!invocationStarted) {
                    try {
                        costBudgetService.begin(ctx, candidate.getServiceId(), requestId, requestStartedAt);
                        invocationStarted = true;
                    } catch (CostLimitExceededException e) {
                        if (isModelOnlyBudgetLimit(e)) {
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

                var control = costBudgetService.attempt(requestId);
                AtomicReference<Long> recordedAttempt = new AtomicReference<>();
                AtomicBoolean permitSucceeded = new AtomicBoolean(false);
                long attemptStart = System.currentTimeMillis();
                String response;
                try {
                    response = timeLimiter.execute(control, () -> {
                        costBudgetService.permit(ctx, candidate.getServiceId(), requestId, control);
                        // permit 返回瞬间即标记 sent=true，立即更新归因服务确保任何后续异常与 attempt.serviceId 精确对齐。
                        permitSucceeded.set(true);
                        recordedAttempt.set(costBudgetService.recordUpstreamIntent(
                                tenant.tenantId(), requestId, candidate.getServiceId(), candidate.getProvider(), operation));
                        control.checkActive();
                        String result = providerAdapter.forward(forwardContext);
                        control.complete(UpstreamExecutionOutcome.COMPLETED);
                        recordSynchronousEvidence(recordedAttempt.get(), requestId, candidate, operation, result);
                        return result;
                    });
                } catch (CostLimitExceededException e) {
                    control.complete(UpstreamExecutionOutcome.NOT_SENT);
                    if (isModelOnlyBudgetLimit(e)) {
                        if (plan.pinned()) {
                            terminalHandled = true;
                            costBudgetService.noteFailure(requestId, "BUDGET_CHECK", e.getErrorCode());
                            costBudgetService.abandon(ctx, requestId);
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
                    terminalHandled = true;
                    costBudgetService.noteFailure(requestId, "BUDGET_CHECK", e.getErrorCode());
                    settleOrAbandonAfterBudgetRejection(ctx, tenant, plan, originalBody, operation, requestId, start,
                            lastUpstreamService, lastUpstreamPlanned, lastUpstreamAttemptIndex, lastUpstreamFailure);
                    throw e;
                } catch (CostBudgetUnavailableException e) {
                    control.complete(UpstreamExecutionOutcome.NOT_SENT);
                    terminalHandled = true;
                    costBudgetService.noteFailure(requestId, "BUDGET_CHECK", e.getErrorCode());
                    settleOrAbandonAfterBudgetRejection(ctx, tenant, plan, originalBody, operation, requestId, start,
                            lastUpstreamService, lastUpstreamPlanned, lastUpstreamAttemptIndex, lastUpstreamFailure);
                    throw e;
                } catch (UpstreamFailureException e) {
                    if (permitSucceeded.get()) {
                        lastUpstreamService = candidate;
                        lastUpstreamPlanned = planned;
                        lastUpstreamAttemptIndex = attemptIndex;
                    }
                    control.complete(e.getExecutionOutcome());
                    costBudgetService.recordUpstreamRejection(recordedAttempt.get(), e.getExecutionOutcome());
                    if (e.getExecutionOutcome() == UpstreamExecutionOutcome.NOT_SENT
                            && LlmForwardErrorCodeEnum.UPSTREAM_TIMEOUT.code().equals(e.getErrorCode())
                            && !costBudgetService.hasUpstream(requestId)) {
                        terminalHandled = true;
                        costBudgetService.noteFailure(requestId, "BUDGET_CHECK",
                                new CostBudgetUnavailableException().getErrorCode());
                        costBudgetService.abandon(ctx, requestId);
                        throw new CostBudgetUnavailableException();
                    }
                    if (e.isUpstreamHealthFailure()) {
                        recordCircuitFailureSafely(serviceIdStr);
                    }
                    recordTelemetryFailureSafely(candidate.getServiceId(), e);
                    if (isAnchorCandidate && SmartModelRouter.isAnchorInvalidatingFailure(e)) {
                        stickyAnchorUnhealthy = true;
                    }
                    lastUpstreamFailure = e;

                    // FINDING-02: Responses 强绑定严禁切换候选，按 404/429 精准收尾并透出明确语义。
                    if (plan.pinned()) {
                        if (Integer.valueOf(404).equals(e.getUpstreamStatus())) {
                            notifyPinnedUpstream404Safely(ctx, tenant, plan);
                        }
                        terminalHandled = true;
                        RouteResponseHeaders headers = plan.headersFor(planned, attemptIndex);
                        usageAuditPublisher.publishFailureUsage(ctx, tenant, candidate, requestId, start, operation, e, headers);
                        if (Integer.valueOf(429).equals(e.getUpstreamStatus())) {
                            usageAuditPublisher.publishAudit(ctx, tenant, candidate, originalBody, null, requestId, start,
                                    LlmAuditEvent.STATUS_FAIL, LlmForwardErrorCodeEnum.RESPONSE_CHAIN_RATE_LIMITED.code(),
                                    operation, headers);
                            long retryAfter = smartModelRouter != null
                                    ? smartModelRouter.defaultRateLimitCooldownSeconds() : 20L;
                            throw new RouteRateLimitException(
                                    "previous_response_id 对应原模型触发上游限流，请在 " + retryAfter + " 秒后重试",
                                    LlmForwardErrorCodeEnum.RESPONSE_CHAIN_RATE_LIMITED, retryAfter);
                        }
                        usageAuditPublisher.publishAudit(ctx, tenant, candidate, originalBody, null, requestId, start,
                                LlmAuditEvent.STATUS_FAIL, e.getErrorCode(), operation, headers);
                        throw e;
                    }

                    if (UpstreamRetryPolicy.canRetry(operation, e)
                            && !costBudgetService.blocksAmbiguousRetry(e.getExecutionOutcome())) {
                        recordFailover("upstream_retryable");
                        log.warn("[llm-routing] 候选模型可安全重试失败，尝试下一候选: requestId={}, serviceId={}, reason={}",
                                requestId, candidate.getServiceId(), e.getMessage());
                        continue;
                    }
                    terminalHandled = true;
                    RouteResponseHeaders headers = plan.headersFor(planned, attemptIndex);
                    usageAuditPublisher.publishFailureUsage(ctx, tenant, candidate, requestId, start, operation, e, headers);
                    usageAuditPublisher.publishAudit(ctx, tenant, candidate, originalBody, null, requestId, start,
                            LlmAuditEvent.STATUS_FAIL, e.getErrorCode(), operation, headers);
                    throw e;
                } catch (ClientException e) {
                    if (permitSucceeded.get()) {
                        lastUpstreamService = candidate;
                        lastUpstreamPlanned = planned;
                        lastUpstreamAttemptIndex = attemptIndex;
                    }
                    control.complete(permitSucceeded.get()
                            ? UpstreamExecutionOutcome.UNKNOWN : UpstreamExecutionOutcome.NOT_SENT);
                    terminalHandled = true;
                    costBudgetService.noteFailure(requestId, guard.failureStage(e), e.getErrorCode());
                    LlmServiceDO attributed = lastUpstreamService != null ? lastUpstreamService : candidate;
                    RouteResponseHeaders headers = lastUpstreamPlanned != null
                            ? plan.headersFor(lastUpstreamPlanned, lastUpstreamAttemptIndex)
                            : plan.headersFor(planned, attemptIndex);
                    UpstreamExecutionOutcome explicitOutcome = permitSucceeded.get()
                            ? UpstreamExecutionOutcome.UNKNOWN
                            : (lastUpstreamFailure != null ? lastUpstreamFailure.getExecutionOutcome() : null);
                    usageAuditPublisher.settleRejectedAttempt(ctx, tenant, attributed, requestId, start,
                            operation, explicitOutcome, headers);
                    usageAuditPublisher.publishAudit(ctx, tenant, attributed, originalBody, null, requestId, start,
                            LlmAuditEvent.STATUS_FAIL, e.getErrorCode(), operation, headers);
                    throw e;
                } catch (RuntimeException e) {
                    if (permitSucceeded.get()) {
                        lastUpstreamService = candidate;
                        lastUpstreamPlanned = planned;
                        lastUpstreamAttemptIndex = attemptIndex;
                    }
                    control.complete(permitSucceeded.get()
                            ? UpstreamExecutionOutcome.UNKNOWN : UpstreamExecutionOutcome.NOT_SENT);
                    terminalHandled = true;
                    costBudgetService.noteFailure(requestId,
                            costBudgetService.hasUpstream(requestId) ? "UPSTREAM" : "DISPATCH", guard.errorCode(e));
                    LlmServiceDO attributed = lastUpstreamService != null ? lastUpstreamService : candidate;
                    RouteResponseHeaders headers = lastUpstreamPlanned != null
                            ? plan.headersFor(lastUpstreamPlanned, lastUpstreamAttemptIndex)
                            : plan.headersFor(planned, attemptIndex);
                    UpstreamExecutionOutcome explicitOutcome = permitSucceeded.get()
                            ? UpstreamExecutionOutcome.UNKNOWN
                            : (lastUpstreamFailure != null ? lastUpstreamFailure.getExecutionOutcome() : null);
                    usageAuditPublisher.settleRejectedAttempt(ctx, tenant, attributed, requestId, start,
                            operation, explicitOutcome, headers);
                    throw e;
                }

                // 上游已成功返回：先标记终态接管并执行 finalizing，非关键旁路严格隔离且不再落入失败结算分支。
                terminalHandled = true;
                long e2eMs = Math.max(1L, System.currentTimeMillis() - attemptStart);
                costBudgetService.finalizing(requestId);
                recordCircuitSuccessSafely(serviceIdStr);
                recordTelemetrySuccessSafely(candidate.getServiceId(), 0L, e2eMs);
                return new AutoBlockingExecutionResult(
                        candidate, candidateRateCtx, response, attemptIndex, plan.headersFor(planned, attemptIndex), e2eMs);
            }
        } catch (RuntimeException escaped) {
            if (invocationStarted && !terminalHandled) {
                boolean hasUpstream = costBudgetService.hasUpstream(requestId);
                costBudgetService.noteFailure(requestId,
                        hasUpstream ? "UPSTREAM" : guard.failureStage(escaped), guard.errorCode(escaped));
                if (hasUpstream) {
                    LlmServiceDO attributed = lastUpstreamService != null
                            ? lastUpstreamService
                            : (currentCandidate != null ? currentCandidate : firstCandidate.service());
                    RouteResponseHeaders headers = lastUpstreamPlanned != null
                            ? plan.headersFor(lastUpstreamPlanned, lastUpstreamAttemptIndex)
                            : (currentPlanned != null ? plan.headersFor(currentPlanned, currentAttemptIndex) : null);
                    UpstreamExecutionOutcome explicitOutcome = lastUpstreamFailure != null
                            ? lastUpstreamFailure.getExecutionOutcome() : UpstreamExecutionOutcome.UNKNOWN;
                    usageAuditPublisher.settleRejectedAttempt(ctx, tenant, attributed, requestId, start,
                            operation, explicitOutcome, headers);
                    if (escaped instanceof ClientException clientEx) {
                        usageAuditPublisher.publishAudit(ctx, tenant, attributed, originalBody, null, requestId, start,
                                LlmAuditEvent.STATUS_FAIL, clientEx.getErrorCode(), operation, headers);
                    }
                } else {
                    costBudgetService.abandon(ctx, requestId);
                }
            }
            if (!failureNotified) {
                failureNotified = true;
                notifyAutoFailureSafely(ctx, tenant, plan, stickyAnchorUnhealthy);
            }
            throw escaped;
        }

        // 全部候选耗尽收尾：已有上游执行严格归因于 lastUpstreamService；否则若已建调用行则清理占位。
        if (costBudgetService.hasUpstream(requestId) && lastUpstreamService != null) {
            RouteResponseHeaders headers = lastUpstreamPlanned != null
                    ? plan.headersFor(lastUpstreamPlanned, lastUpstreamAttemptIndex) : null;
            UpstreamFailureException terminal = lastUpstreamFailure != null ? lastUpstreamFailure
                    : new UpstreamFailureException(LlmForwardErrorCodeEnum.ROUTER_FAILED.message(),
                    LlmForwardErrorCodeEnum.ROUTER_FAILED, false, UpstreamExecutionOutcome.UNKNOWN);
            usageAuditPublisher.publishFailureUsage(
                    ctx, tenant, lastUpstreamService, requestId, start, operation, terminal, headers);
            usageAuditPublisher.publishAudit(ctx, tenant, lastUpstreamService, originalBody, null,
                    requestId, start, LlmAuditEvent.STATUS_FAIL, terminal.getErrorCode(), operation, headers);
            notifyAutoFailureSafely(ctx, tenant, plan, stickyAnchorUnhealthy);
            throw terminal;
        }
        if (invocationStarted) {
            String failureCode = lastLocalRejection instanceof AbstractException ae
                    ? ae.getErrorCode() : LlmForwardErrorCodeEnum.ROUTER_FAILED.code();
            costBudgetService.noteFailure(requestId, "DISPATCH", failureCode);
            costBudgetService.abandon(ctx, requestId);
        }
        notifyAutoFailureSafely(ctx, tenant, plan, stickyAnchorUnhealthy);
        throw new ClientException("当前租户符合条件的候选模型均暂不可用，请稍后重试",
                LlmForwardErrorCodeEnum.ROUTER_FAILED);
    }

    /** 仅当全部预算超限命中均属于单模型作用域（{@code "LLM"}）时允许切换下一候选。 */
    public static boolean isModelOnlyBudgetLimit(CostLimitExceededException e) {
        if (e == null || e.getStatus() == null || e.getStatus().limits() == null
                || e.getStatus().limits().isEmpty()) {
            return false;
        }
        return e.getStatus().limits().stream().allMatch(hit -> "LLM".equals(hit.scope()));
    }

    private void settleOrAbandonAfterBudgetRejection(UserContext ctx,
                                                     TenantSnapshot tenant,
                                                     RoutingPlan plan,
                                                     String originalBody,
                                                     ModelOperation operation,
                                                     String requestId,
                                                     long start,
                                                     LlmServiceDO lastUpstreamService,
                                                     RoutingPlan.PlannedCandidate lastUpstreamPlanned,
                                                     int lastUpstreamAttemptIndex,
                                                     UpstreamFailureException lastUpstreamFailure) {
        if (costBudgetService.hasUpstream(requestId) && lastUpstreamService != null) {
            RouteResponseHeaders headers = lastUpstreamPlanned != null
                    ? plan.headersFor(lastUpstreamPlanned, lastUpstreamAttemptIndex) : null;
            UpstreamExecutionOutcome outcome = lastUpstreamFailure != null
                    ? lastUpstreamFailure.getExecutionOutcome() : UpstreamExecutionOutcome.UNKNOWN;
            usageAuditPublisher.settleRejectedAttempt(ctx, tenant, lastUpstreamService, requestId, start,
                    operation, outcome, headers);
            usageAuditPublisher.publishAudit(ctx, tenant, lastUpstreamService, originalBody, null, requestId, start,
                    LlmAuditEvent.STATUS_FAIL,
                    lastUpstreamFailure != null ? lastUpstreamFailure.getErrorCode()
                            : LlmForwardErrorCodeEnum.ROUTER_FAILED.code(),
                    operation, headers);
        } else {
            costBudgetService.abandon(ctx, requestId);
        }
    }

    private void recordCircuitSuccessSafely(String serviceId) {
        try {
            circuitBreaker.recordSuccess(serviceId);
        } catch (RuntimeException e) {
            log.debug("[llm-forward] 熔断成功记账异常（忽略以保护主响应与终态结算）: serviceId={}", serviceId, e);
        }
    }

    private void recordCircuitFailureSafely(String serviceId) {
        try {
            circuitBreaker.recordFailure(serviceId);
        } catch (RuntimeException e) {
            log.debug("[llm-forward] 熔断失败记账异常（忽略以保护错误归因与切换流程）: serviceId={}", serviceId, e);
        }
    }

    private void recordTelemetrySuccessSafely(Long serviceId, long ttftMs, long e2eMs) {
        if (metricsTracker == null) {
            return;
        }
        try {
            metricsTracker.recordSuccess(serviceId, ttftMs, e2eMs);
        } catch (RuntimeException e) {
            log.debug("[llm-routing] 遥测成功上报异常（忽略以保护主响应与终态结算）: serviceId={}", serviceId, e);
        }
    }

    private void recordTelemetryFailureSafely(Long serviceId, UpstreamFailureException failure) {
        if (metricsTracker == null) {
            return;
        }
        try {
            metricsTracker.recordFailure(serviceId, failure);
        } catch (RuntimeException e) {
            log.debug("[llm-routing] 遥测失败上报异常（忽略以保护错误归因与切换流程）: serviceId={}", serviceId, e);
        }
    }

    private void notifyAutoFailureSafely(UserContext ctx, TenantSnapshot tenant,
                                         RoutingPlan plan, boolean stickyAnchorUnhealthy) {
        if (smartModelRouter == null) {
            return;
        }
        try {
            smartModelRouter.onAutoExecutionFailure(ctx, tenant, plan, stickyAnchorUnhealthy);
        } catch (RuntimeException e) {
            log.debug("[llm-routing] 同步失败粘性回调异常（忽略）: tenantId={}", tenant.tenantId(), e);
        }
    }

    private void notifyPinnedUpstream404Safely(UserContext ctx, TenantSnapshot tenant, RoutingPlan plan) {
        if (smartModelRouter == null) {
            return;
        }
        try {
            smartModelRouter.onPinnedResponsesUpstream404(ctx, tenant, plan);
        } catch (RuntimeException e) {
            log.debug("[llm-routing] 清理强绑定 404 映射异常（忽略）: tenantId={}", tenant.tenantId(), e);
        }
    }

    private void recordFailover(String reason) {
        if (meterRegistry == null) {
            return;
        }
        try {
            meterRegistry.counter("verse.llm.routing.failover", "reason", reason).increment();
        } catch (RuntimeException e) {
            log.debug("[llm-routing] 故障切换指标记录异常（忽略）: reason={}", reason, e);
        }
    }

    /** 单次服务转发 + 韧性包裹：预算检查 → 输出上限 → 限流 → 熔断 → 超时与安全重试。 */
    public String forwardWithResilience(LlmServiceDO service, RateLimitContext rateCtx,
                                        String body, ModelOperation operation,
                                        UserContext ctx, String requestId) {
        return forwardWithResilience(null, service, rateCtx, body, operation, ctx, requestId);
    }

    private String forwardWithResilience(TenantSnapshot tenant, LlmServiceDO service, RateLimitContext rateCtx,
                                         String body, ModelOperation operation,
                                         UserContext ctx, String requestId) {
        costBudgetService.check(ctx, service.getServiceId());
        // 降级到备用服务时也按实际服务的 API 限额校验，不沿用主服务限额。
        String effectiveBody = guard.apiOutputBody(service, body, operation);
        rateLimiter.check(rateCtx);

        String serviceId = String.valueOf(service.getServiceId());
        if (circuitBreaker.isOpen(serviceId)) {
            throw new UpstreamFailureException(LlmForwardErrorCodeEnum.MODEL_CIRCUIT_OPEN.message(),
                    LlmForwardErrorCodeEnum.MODEL_CIRCUIT_OPEN, true, UpstreamExecutionOutcome.NOT_SENT);
        }

        UpstreamProtocol protocol = modelResolver.protocolFor(service, operation);
        ForwardContext forwardContext = tenant == null
                ? guard.buildForwardContext(service, effectiveBody, operation, protocol)
                : guard.buildForwardContext(tenant, service, effectiveBody, operation, protocol);

        int maxAttempts = Math.max(1, upstreamProperties.getMaxRetries() + 1);
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            costBudgetService.check(ctx, service.getServiceId());
            if (attempt > 1) {
                rateLimiter.check(rateCtx);
            }
            var control = costBudgetService.attempt(requestId);
            AtomicReference<Long> recordedAttempt = new AtomicReference<>();
            long attemptStart = System.currentTimeMillis();
            String response;
            try {
                response = timeLimiter.execute(control, () -> {
                    costBudgetService.permit(ctx, service.getServiceId(), requestId, control);
                    recordedAttempt.set(costBudgetService.recordUpstreamIntent(ctx.getCurrentTenantId(), requestId,
                            service.getServiceId(), service.getProvider(), operation));
                    control.checkActive();
                    String result = providerAdapter.forward(forwardContext);
                    control.complete(UpstreamExecutionOutcome.COMPLETED);
                    recordSynchronousEvidence(recordedAttempt.get(), requestId, service, operation, result);
                    return result;
                });
            } catch (UpstreamFailureException e) {
                control.complete(e.getExecutionOutcome());
                costBudgetService.recordUpstreamRejection(recordedAttempt.get(), e.getExecutionOutcome());
                if (e.getExecutionOutcome() == UpstreamExecutionOutcome.NOT_SENT
                        && LlmForwardErrorCodeEnum.UPSTREAM_TIMEOUT.code().equals(e.getErrorCode())
                        && !costBudgetService.hasUpstream(requestId)) {
                    throw new CostBudgetUnavailableException();
                }
                if (e.isUpstreamHealthFailure()) {
                    recordCircuitFailureSafely(serviceId);
                }
                recordTelemetryFailureSafely(service.getServiceId(), e);
                if (!UpstreamRetryPolicy.canRetry(operation, e) || attempt >= maxAttempts
                        || costBudgetService.blocksAmbiguousRetry(e.getExecutionOutcome())) {
                    throw e;
                }
                log.warn("[llm-forward] 上游调用失败，第 {} 次重试: serviceId={}, reason={}",
                        attempt, serviceId, e.getMessage());
                continue;
            }
            costBudgetService.finalizing(requestId);
            recordCircuitSuccessSafely(serviceId);
            recordTelemetrySuccessSafely(service.getServiceId(), 0L, Math.max(1L, System.currentTimeMillis() - attemptStart));
            return response;
        }
        throw new UpstreamFailureException(LlmForwardErrorCodeEnum.FORWARD_FAILED.message(),
                LlmForwardErrorCodeEnum.FORWARD_FAILED, true);
    }

    private LlmServiceDO resolveValidFallback(TenantSnapshot tenant, LlmServiceDO primary,
                                              Long tenantId, ModelOperation operation) {
        if (!tenant.entitlement().fallbackEnabled()) {
            return null;
        }
        LlmServiceDO fallbackService = fallbackExecutor.resolveFallback(primary);
        if (fallbackService == null) {
            return null;
        }
        try {
            if (!tenantId.equals(fallbackService.getTenantId())
                    || !Integer.valueOf(1).equals(fallbackService.getStatus())
                    || Integer.valueOf(1).equals(fallbackService.getDelFlag())) {
                return null;
            }
            modelResolver.requireBinding(fallbackService, operation);
            UpstreamProtocol fallbackProtocol = modelResolver.protocolFor(fallbackService, operation);
            if (!LlmPlanPolicy.isOperationAllowed(tenant.entitlement(), operation)
                    || !LlmPlanPolicy.isProtocolAllowed(tenant.entitlement(), fallbackProtocol)) {
                return null;
            }
            return fallbackService;
        } catch (ClientException unsupported) {
            return null;
        }
    }

    private void recordSynchronousEvidence(Long attemptId, String requestId, LlmServiceDO service,
                                           ModelOperation operation, String response) {
        if (attemptId == null) {
            return;
        }
        try {
            JSONObject envelope = JSON.parseObject(response);
            if (envelope == null || envelope.containsKey("error")) {
                return;
            }
            boolean complete = switch (operation) {
                case CHAT_COMPLETIONS -> envelope.getJSONArray("choices") != null
                        && !envelope.getJSONArray("choices").isEmpty();
                case RESPONSES -> "completed".equals(envelope.getString("status"));
                case EMBEDDINGS, IMAGE_GENERATION -> envelope.getJSONArray("data") != null
                        && !envelope.getJSONArray("data").isEmpty();
                case RERANK -> envelope.getJSONArray("results") != null
                        && !envelope.getJSONArray("results").isEmpty();
                default -> false;
            };
            if (complete) {
                costBudgetService.recordUpstreamCompletion(attemptId, requestId,
                        usageNormalizerRegistry.normalize(service.getProvider(), envelope));
            }
        } catch (RuntimeException invalid) {
            log.debug("[llm-cost] 上游响应缺少可提前持久化的结算证据: requestId={}", requestId);
        }
    }
}
