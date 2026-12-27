package com.yonagi.verse.modules.llm.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.BudgetInvocationMode;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.InvocationSource;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.provider.AdapterExchange;
import com.yonagi.verse.modules.llm.infra.provider.MediaOperationAdapter;
import com.yonagi.verse.modules.llm.infra.provider.ProviderAdapter;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import com.yonagi.verse.modules.usage.api.UsageNormalizerRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;

/**
 * 音频媒体协议族编排器（覆盖语音合成 Speech 与音频转写 Transcription）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LlmMediaForwardOrchestrator {

    private final ModelResolver modelResolver;
    private final ProviderAdapter providerAdapter;
    private final RateLimiter rateLimiter;
    private final CircuitBreaker circuitBreaker;
    private final UsageNormalizerRegistry usageNormalizerRegistry;
    private final InvocationBudgetPort costBudgetService;
    private final LlmForwardGuard guard;
    private final LlmUsageAuditPublisher usageAuditPublisher;

    public AdapterExchange.Result media(UserContext ctx, ModelOperation operation, String modelAlias,
                                        AdapterExchange.Request request, String requestId,
                                        Instant requestStartedAt) {
        if (RouteAliasResolver.isReservedAlias(modelAlias)) {
            throw new ClientException("智能模型路由当前仅支持 Chat Completions 与 Responses 操作",
                    LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }
        TenantSnapshot tenant = guard.requireTenant(ctx);
        LlmServiceDO service = modelResolver.resolve(tenant.tenantId(), modelAlias);
        UpstreamProtocol protocol = modelResolver.protocolFor(service, operation);
        guard.requirePlanAllows(tenant, operation, protocol);
        RateLimitContext rateCtx = guard.buildRateContext(ctx, tenant, service);
        costBudgetService.check(ctx, service.getServiceId());
        rateLimiter.check(rateCtx);
        String serviceId = String.valueOf(service.getServiceId());
        if (circuitBreaker.isOpen(serviceId)) {
            throw new UpstreamFailureException(LlmForwardErrorCodeEnum.MODEL_CIRCUIT_OPEN.message(),
                    LlmForwardErrorCodeEnum.MODEL_CIRCUIT_OPEN, true, UpstreamExecutionOutcome.NOT_SENT);
        }
        ForwardContext context = guard.buildForwardContext(tenant, service, null, operation, protocol);
        if (!(providerAdapter instanceof MediaOperationAdapter mediaAdapter)) {
            throw new ClientException(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }
        String safeRequest = usageAuditPublisher.mediaPreview(request);
        long start = requestStartedAt.toEpochMilli();
        costBudgetService.begin(ctx, service.getServiceId(), requestId, requestStartedAt, BudgetInvocationMode.MEDIA);
        try {
            costBudgetService.permit(ctx, service.getServiceId(), requestId);
        } catch (RuntimeException rejection) {
            costBudgetService.noteFailure(requestId, "BUDGET_CHECK", guard.errorCode(rejection));
            costBudgetService.abandon(ctx, requestId);
            throw rejection;
        }
        Long attemptId = costBudgetService.recordUpstreamIntent(tenant.tenantId(), requestId, service.getServiceId(),
                service.getProvider(), operation);
        try {
            AdapterExchange.Result result = mediaAdapter.invoke(context, request);
            costBudgetService.finalizing(requestId);
            circuitBreaker.recordSuccess(serviceId);
            JSONObject envelope = new JSONObject();
            if (result.usage().raw() != null) {
                envelope.put("usage", result.usage().raw());
            }
            if (result.usage().audioDurationMs() != null) {
                envelope.put("verse_audio_duration_ms", result.usage().audioDurationMs());
            }
            UsageBreakdown normalized = usageNormalizerRegistry.normalize(service.getProvider(), envelope);
            costBudgetService.recordUpstreamCompletion(attemptId, requestId, normalized);
            guard.settleRateLimitSafely(rateCtx, guard.safeTokenCount(normalized.totalTokens()));
            usageAuditPublisher.publishTokenUsage(ctx, tenant.tenantId(), service, envelope, requestId,
                    LlmAuditEvent.STATUS_SUCCESS, start, operation);
            String auditResponse = JSON.toJSONString(
                    result instanceof AdapterExchange.BinaryResult binary ? binary.auditMetadata() : Map.of());
            usageAuditPublisher.publishAudit(ctx, tenant, service, safeRequest, auditResponse, requestId, start,
                    LlmAuditEvent.STATUS_SUCCESS, null, operation);
            return result;
        } catch (UpstreamFailureException e) {
            costBudgetService.recordUpstreamRejection(attemptId, e.getExecutionOutcome());
            if (e.isUpstreamHealthFailure()) {
                circuitBreaker.recordFailure(serviceId);
            }
            usageAuditPublisher.publishFailureUsage(ctx, tenant, service, requestId, start, operation, e);
            usageAuditPublisher.publishAudit(ctx, tenant, service, safeRequest, null, requestId, start,
                    LlmAuditEvent.STATUS_FAIL, e.getErrorCode(), operation);
            throw e;
        } catch (ClientException e) {
            // 发送后失败由适配器携带执行证据；普通业务错误仅用于发送前校验。
            try {
                costBudgetService.recordUpstreamRejection(attemptId, UpstreamExecutionOutcome.NOT_SENT);
            } catch (RuntimeException evidenceFailure) {
                // 原校验错误和 NOT_SENT 终态仍须接管，结算事务可以重建未发送证据。
                log.warn("[llm-cost] 未发送证据待终态结算接管: requestId={}", requestId, evidenceFailure);
            }
            costBudgetService.noteFailure(requestId, "DISPATCH", e.getErrorCode());
            usageAuditPublisher.publishTokenUsage(ctx, tenant.tenantId(), service, null, requestId,
                    LlmAuditEvent.STATUS_FAIL, TokenUsageEvent.SOURCE_UNKNOWN, start, operation,
                    InvocationSource.API_KEY, UpstreamExecutionOutcome.NOT_SENT);
            usageAuditPublisher.publishAudit(ctx, tenant, service, safeRequest, null, requestId, start,
                    LlmAuditEvent.STATUS_FAIL, e.getErrorCode(), operation);
            throw e;
        } catch (RuntimeException e) {
            costBudgetService.noteFailure(requestId, "UPSTREAM", guard.errorCode(e));
            usageAuditPublisher.publishTokenUsage(ctx, tenant.tenantId(), service, null, requestId,
                    LlmAuditEvent.STATUS_FAIL, start, operation);
            usageAuditPublisher.publishAudit(ctx, tenant, service, safeRequest, null, requestId, start,
                    LlmAuditEvent.STATUS_FAIL, guard.errorCode(e), operation);
            throw e;
        }
    }
}
