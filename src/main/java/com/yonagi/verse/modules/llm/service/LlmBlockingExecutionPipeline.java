package com.yonagi.verse.modules.llm.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.CostBudgetUnavailableException;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.FallbackExecutor;
import com.yonagi.verse.modules.llm.domain.LlmPlanPolicy;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.infra.config.LlmUpstreamProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.provider.ProviderAdapter;
import com.yonagi.verse.modules.llm.infra.resilience.Resilience4jTimeLimiter;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.UsageNormalizerRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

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
            try {
                String response = timeLimiter.execute(control, () -> {
                    costBudgetService.permit(ctx, service.getServiceId(), requestId, control);
                    recordedAttempt.set(costBudgetService.recordUpstreamIntent(ctx.getCurrentTenantId(), requestId,
                            service.getServiceId(), service.getProvider(), operation));
                    control.checkActive();
                    String result = providerAdapter.forward(forwardContext);
                    control.complete(UpstreamExecutionOutcome.COMPLETED);
                    recordSynchronousEvidence(recordedAttempt.get(), requestId, service, operation, result);
                    return result;
                });
                costBudgetService.finalizing(requestId);
                circuitBreaker.recordSuccess(serviceId);
                return response;
            } catch (UpstreamFailureException e) {
                control.complete(e.getExecutionOutcome());
                costBudgetService.recordUpstreamRejection(recordedAttempt.get(), e.getExecutionOutcome());
                if (e.getExecutionOutcome() == UpstreamExecutionOutcome.NOT_SENT
                        && LlmForwardErrorCodeEnum.UPSTREAM_TIMEOUT.code().equals(e.getErrorCode())
                        && !costBudgetService.hasUpstream(requestId)) {
                    throw new CostBudgetUnavailableException();
                }
                if (e.isUpstreamHealthFailure()) {
                    circuitBreaker.recordFailure(serviceId);
                }
                if (!UpstreamRetryPolicy.canRetry(operation, e) || attempt >= maxAttempts
                        || costBudgetService.blocksAmbiguousRetry(e.getExecutionOutcome())) {
                    throw e;
                }
                log.warn("[llm-forward] 上游调用失败，第 {} 次重试: serviceId={}, reason={}",
                        attempt, serviceId, e.getMessage());
            }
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
