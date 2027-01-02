package com.yonagi.verse.modules.llm.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.async.api.DomainEvent;
import com.yonagi.verse.common.async.api.DomainEventPublisher;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.CostCalculator;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.InvocationSource;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.RouteResponseHeaders;
import com.yonagi.verse.modules.llm.api.UpstreamCompletionProof;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.provider.AdapterExchange;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.usage.api.CostResult;
import com.yonagi.verse.modules.usage.api.CostStatus;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import com.yonagi.verse.modules.usage.api.UsageNormalizerRegistry;
import com.yonagi.verse.modules.usage.api.UserModelUsageFactPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Instant;

/**
 * LLM 转发用量标准化、成本计算、预算终态结算与审计事件发布器。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LlmUsageAuditPublisher {

    private static final int AUDIT_MAX_LENGTH = 16_384;

    private final DomainEventPublisher eventPublisher;
    private final UsageNormalizerRegistry usageNormalizerRegistry;
    private final PricingResolver pricingResolver;
    private final CostCalculator costCalculator;
    private final InvocationBudgetPort costBudgetService;
    private final UserModelUsageFactPublisher userModelUsagePublisher;
    private final LlmForwardGuard guard;

    @Value("${verse.llm.costing.enabled:true}")
    private boolean costingEnabled = true;

    public String settleAndPublish(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                   RateLimitContext rateCtx, String body, String response,
                                   String requestId, long start, ModelOperation operation) {
        return settleAndPublish(ctx, tenant, service, rateCtx, body, response, requestId, start, operation, null);
    }

    /** 同步结算返回快照（透出已解析响应 JSON 与归一化用量，供智能路由终态回调零二次解析复用）。 */
    public record SettlementResult(
            /** 原始上游响应字符串。 */
            String response,
            /** 已解析的上游响应 JSON 对象（无法解析时可空）。 */
            JSONObject responseEnvelope,
            /** 归一化后的用量明细。 */
            UsageBreakdown normalizedUsage
    ) {
    }

    public String settleAndPublish(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                   RateLimitContext rateCtx, String body, String response,
                                   String requestId, long start, ModelOperation operation,
                                   RouteResponseHeaders routeHeaders) {
        return settleAndPublishWithDetails(
                ctx, tenant, service, rateCtx, body, response, requestId, start, operation, routeHeaders).response();
    }

    /** 执行同步预算终态结算与审计发布，同时返回已解析响应对象与归一化用量供智能路由回调复用。 */
    public SettlementResult settleAndPublishWithDetails(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                                        RateLimitContext rateCtx, String body, String response,
                                                        String requestId, long start, ModelOperation operation,
                                                        RouteResponseHeaders routeHeaders) {
        costBudgetService.finalizing(requestId);
        JSONObject responseEnvelope = parseResponseEnvelope(response);
        if (operation == ModelOperation.RERANK && responseEnvelope != null) {
            try {
                JSONArray documents = JSON.parseObject(body).getJSONArray("documents");
                if (documents != null) {
                    responseEnvelope.put("verse_rerank_document_count", documents.size());
                }
            } catch (RuntimeException ignored) {
                // 请求已由适配器验证。
            }
        }
        UsageBreakdown normalized = usageNormalizerRegistry.normalize(service.getProvider(), responseEnvelope);
        int totalTokens = guard.safeTokenCount(normalized.totalTokens());
        // 同步结算，保证「拦后续请求」及时生效；token 归属实际服务 serviceId
        guard.settleRateLimitSafely(rateCtx, totalTokens);
        publishTokenUsage(ctx, tenant.tenantId(), service, responseEnvelope, requestId,
                LlmAuditEvent.STATUS_SUCCESS, start, operation, routeHeaders);
        publishAudit(ctx, tenant, service, body, response, requestId, start,
                LlmAuditEvent.STATUS_SUCCESS, null, operation, routeHeaders);
        return new SettlementResult(response, responseEnvelope, normalized);
    }

    /** 重试前被阻断仍保留已执行调用的唯一原终态；初次成本拒绝不产生费用。 */
    public void settleRejectedAttempt(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                      String requestId, long start, ModelOperation operation) {
        settleRejectedAttempt(ctx, tenant, service, requestId, start, operation, null, null);
    }

    /** 支持在多候选切换场景显式传入已确认的上游结果与路由头元数据，避免被后续 NOT_SENT 覆盖。 */
    public void settleRejectedAttempt(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                      String requestId, long start, ModelOperation operation,
                                      UpstreamExecutionOutcome explicitOutcome,
                                      RouteResponseHeaders routeHeaders) {
        if (costBudgetService.hasUpstream(requestId)) {
            UpstreamExecutionOutcome outcome = explicitOutcome != null
                    ? explicitOutcome : costBudgetService.outcome(requestId);
            publishTokenUsage(ctx, tenant.tenantId(), service, null, requestId, LlmAuditEvent.STATUS_FAIL,
                    TokenUsageEvent.SOURCE_UNKNOWN, start, operation, InvocationSource.API_KEY,
                    outcome, null, routeHeaders);
        } else {
            costBudgetService.abandon(ctx, requestId);
        }
    }

    public void publishFailureUsage(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                    String requestId, long start, ModelOperation operation,
                                    UpstreamFailureException failure) {
        publishFailureUsage(ctx, tenant, service, requestId, start, operation, failure, null);
    }

    public void publishFailureUsage(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                    String requestId, long start, ModelOperation operation,
                                    UpstreamFailureException failure, RouteResponseHeaders routeHeaders) {
        costBudgetService.noteFailure(requestId,
                costBudgetService.hasUpstream(requestId) ? "UPSTREAM" : "DISPATCH", failure.getErrorCode());
        if (failure.getExecutionOutcome() == UpstreamExecutionOutcome.NOT_SENT
                && !costBudgetService.hasUpstream(requestId)) {
            costBudgetService.abandon(ctx, requestId);
            return;
        }
        publishTokenUsage(ctx, tenant.tenantId(), service, null, requestId, LlmAuditEvent.STATUS_FAIL,
                TokenUsageEvent.SOURCE_UNKNOWN, start, operation, InvocationSource.API_KEY,
                failure.getExecutionOutcome(), null, routeHeaders);
    }

    public void publishTokenUsage(UserContext ctx, Long tenantId, LlmServiceDO service,
                                  JSONObject responseEnvelope, String requestId, String status,
                                  long requestStartedAt, ModelOperation operation) {
        publishTokenUsage(ctx, tenantId, service, responseEnvelope, requestId, status,
                requestStartedAt, operation, null);
    }

    public void publishTokenUsage(UserContext ctx, Long tenantId, LlmServiceDO service,
                                  JSONObject responseEnvelope, String requestId, String status,
                                  long requestStartedAt, ModelOperation operation,
                                  RouteResponseHeaders routeHeaders) {
        UsageBreakdown evidence = usageNormalizerRegistry.normalize(service.getProvider(), responseEnvelope);
        String usageSource = evidence.valid() ? TokenUsageEvent.SOURCE_EXACT : TokenUsageEvent.SOURCE_UNKNOWN;
        UpstreamExecutionOutcome outcome = LlmAuditEvent.STATUS_SUCCESS.equals(status)
                ? UpstreamExecutionOutcome.COMPLETED : UpstreamExecutionOutcome.UNKNOWN;
        publishTokenUsage(ctx, tenantId, service, responseEnvelope, requestId, status, usageSource,
                requestStartedAt, operation, InvocationSource.API_KEY, outcome, null, routeHeaders);
    }

    public void publishTokenUsage(UserContext ctx, Long tenantId, LlmServiceDO service,
                                  JSONObject responseEnvelope, String requestId, String status,
                                  String usageSource, long requestStartedAt, ModelOperation operation,
                                  InvocationSource source, UpstreamExecutionOutcome outcome) {
        publishTokenUsage(ctx, tenantId, service, responseEnvelope, requestId, status, usageSource,
                requestStartedAt, operation, source, outcome, null, null);
    }

    public void publishTokenUsage(UserContext ctx, Long tenantId, LlmServiceDO service,
                                  JSONObject responseEnvelope, String requestId, String status,
                                  String usageSource, long requestStartedAt, ModelOperation operation,
                                  InvocationSource source, UpstreamExecutionOutcome outcome,
                                  UpstreamCompletionProof proof) {
        publishTokenUsage(ctx, tenantId, service, responseEnvelope, requestId, status, usageSource,
                requestStartedAt, operation, source, outcome, proof, null);
    }

    public void publishTokenUsage(UserContext ctx, Long tenantId, LlmServiceDO service,
                                  JSONObject responseEnvelope, String requestId, String status,
                                  String usageSource, long requestStartedAt, ModelOperation operation,
                                  InvocationSource source, UpstreamExecutionOutcome outcome,
                                  UpstreamCompletionProof proof, RouteResponseHeaders routeHeaders) {
        costBudgetService.finalizing(requestId);
        if (!costingEnabled) {
            costBudgetService.markUnknown(tenantId, ctx.getApiKeyId(), requestId, "COSTING_DISABLED");
            if (!userModelUsagePublisher.enabled()) {
                return;
            }
        }
        TokenUsageEvent event = new TokenUsageEvent();
        event.setUserId(ctx.getUserId());
        event.setTenantId(tenantId);
        event.setApiKeyId(ctx.getApiKeyId());
        event.setSource(source.name());
        event.setServiceId(service.getServiceId());
        event.setModel(service.getName());
        if (routeHeaders != null) {
            event.setRequestedModel(routeHeaders.requestedModel());
            event.setRouteStrategy(routeHeaders.strategy());
        }
        event.setOperation(operation.name());
        event.setRequestId(requestId);
        event.setStatus(status);
        event.setExecutionOutcome(outcome);
        event.setUsageSource(usageSource);
        Instant started = Instant.ofEpochMilli(requestStartedAt);
        event.setRequestStartedAt(started);
        try {
            UsageBreakdown normalized = usageNormalizerRegistry.normalize(service.getProvider(), responseEnvelope);
            event.setNormalizedUsage(normalized);
            // 缺失 Token 证据必须保持空值，不能写成精确零消耗。
            event.setPromptTokens(normalized.inputTokens() == null ? null : guard.safeTokenCount(normalized.inputTokens()));
            event.setCompletionTokens(normalized.outputTokens() == null ? null : guard.safeTokenCount(normalized.outputTokens()));
            event.setTotalTokens(normalized.totalTokens() == null ? null : guard.safeTokenCount(normalized.totalTokens()));
            if (operation == ModelOperation.IMAGE_GENERATION && responseEnvelope != null
                    && responseEnvelope.getJSONArray("data") != null) {
                event.setImageCount(responseEnvelope.getJSONArray("data").size());
            }
            if (operation == ModelOperation.RERANK && responseEnvelope != null
                    && responseEnvelope.getInteger("verse_rerank_document_count") != null) {
                event.setRerankDocumentCount(responseEnvelope.getInteger("verse_rerank_document_count"));
            }
            if (operation == ModelOperation.TRANSCRIPTION && responseEnvelope != null) {
                event.setAudioDurationMs(responseEnvelope.getLong("verse_audio_duration_ms"));
            }
            event.setUsageDetailsJson(normalized.rawUsage() == null
                    ? null : JSON.toJSONString(normalized.rawUsage()));
            // 交付失败不抹掉已知消耗；部分用量的未知余量由 executionOutcome 保留预算栅栏。
            if (!costingEnabled) {
                event.setCostResult(CostResult.of(CostStatus.UNCALCULABLE));
            } else if (LlmAuditEvent.STATUS_SUCCESS.equals(status)
                    || (normalized.valid() && (source == InvocationSource.PLAYGROUND
                    || outcome == UpstreamExecutionOutcome.UNKNOWN || outcome == UpstreamExecutionOutcome.COMPLETED))) {
                PricingSnapshot pricing = pricingResolver.resolve(tenantId, service.getServiceId(), started);
                event.setPricingSnapshot(pricing);
                event.setCostResult(costCalculator.calculate(LlmAuditEvent.STATUS_SUCCESS, normalized, pricing));
            } else if (source == InvocationSource.PLAYGROUND || outcome == UpstreamExecutionOutcome.UNKNOWN
                    || outcome == UpstreamExecutionOutcome.COMPLETED) {
                event.setCostResult(CostResult.of(CostStatus.UNCALCULABLE));
            } else {
                event.setCostResult(CostResult.of(CostStatus.NOT_CHARGEABLE));
            }
        } catch (Exception e) {
            // 计费属于旁路能力，失败时记录为不可计算，不能覆盖已经取得的上游响应。
            log.warn("[llm-cost] 计算费用失败: tenantId={}, serviceId={}, requestId={}",
                    tenantId, service.getServiceId(), requestId, e);
            event.setCostResult(CostResult.of(CostStatus.UNCALCULABLE));
        }
        // Outbox 写入成功才代表计费用量事件已被可靠接管；失败必须显式向上传播。
        if (costingEnabled) {
            if (proof == null) {
                costBudgetService.settle(event);
            } else {
                costBudgetService.settle(event, proof);
            }
        } else {
            try {
                userModelUsagePublisher.publish(event);
            } catch (RuntimeException failure) {
                log.error("[personal-usage] 活动事实未接管 requestId={}, failureType={}",
                        requestId, failure.getClass().getSimpleName());
            }
        }
    }

    public void publishAudit(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                             String body, String response, String requestId,
                             long start, String status, String errorCode, ModelOperation operation) {
        publishAudit(ctx, tenant, service, body, response, requestId, start, status, errorCode, operation, null);
    }

    public void publishAudit(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                             String body, String response, String requestId,
                             long start, String status, String errorCode, ModelOperation operation,
                             RouteResponseHeaders routeHeaders) {
        if (!Integer.valueOf(1).equals(tenant.auditEnabled()) || !tenant.entitlement().auditEnabled()) {
            return;
        }
        LlmAuditEvent event = new LlmAuditEvent();
        event.setRequestId(requestId);
        event.setUserId(ctx.getUserId());
        event.setTenantId(tenant.tenantId());
        event.setApiKeyId(ctx.getApiKeyId());
        event.setServiceId(service.getServiceId());
        event.setModel(service.getName());
        applyRouteAuditFields(event, routeHeaders);
        event.setPrompt(boundedAudit(body, operation));
        event.setResponse(boundedAudit(response, operation));
        event.setLatencyMs((int) (System.currentTimeMillis() - start));
        event.setStatus(status);
        event.setErrorCode(errorCode);
        if (LlmAuditEvent.STATUS_SUCCESS.equals(status)) {
            // Responses 使用 input/output_tokens；统一解析后写入审计，避免丢失其用量。
            UsageBreakdown usage = usageNormalizerRegistry.normalize(service.getProvider(),
                    parseResponseEnvelope(response));
            event.setPromptTokens(usage.inputTokens() == null ? null : guard.safeTokenCount(usage.inputTokens()));
            event.setCompletionTokens(usage.outputTokens() == null ? null : guard.safeTokenCount(usage.outputTokens()));
            event.setTotalTokens(usage.totalTokens() == null ? null : guard.safeTokenCount(usage.totalTokens()));
        }
        publishEventSafely(event);
    }

    public void publishAuditStream(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                   String body, String response, String requestId, long start,
                                   JSONObject usage, String status, String errorCode,
                                   InvocationSource source) {
        publishAuditStream(ctx, tenant, service, body, response, requestId, start,
                usage, status, errorCode, source, null);
    }

    public void publishAuditStream(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                   String body, String response, String requestId, long start,
                                   JSONObject usage, String status, String errorCode,
                                   InvocationSource source, RouteResponseHeaders routeHeaders) {
        if (!Integer.valueOf(1).equals(tenant.auditEnabled()) || !tenant.entitlement().auditEnabled()) {
            return;
        }
        LlmAuditEvent event = new LlmAuditEvent();
        event.setRequestId(requestId);
        event.setUserId(ctx.getUserId());
        event.setTenantId(tenant.tenantId());
        event.setApiKeyId(ctx.getApiKeyId());
        event.setSource(source.name());
        event.setServiceId(service.getServiceId());
        event.setModel(service.getName());
        applyRouteAuditFields(event, routeHeaders);
        if (source == InvocationSource.API_KEY) {
            event.setPrompt(body);
            event.setResponse(response);
        }
        event.setLatencyMs((int) (System.currentTimeMillis() - start));
        event.setStatus(status);
        event.setErrorCode(errorCode);
        event.setPromptTokens(guard.getInt(usage, "prompt_tokens"));
        event.setCompletionTokens(guard.getInt(usage, "completion_tokens"));
        event.setTotalTokens(guard.getInt(usage, "total_tokens"));
        publishEventSafely(event);
    }

    private void applyRouteAuditFields(LlmAuditEvent event, RouteResponseHeaders routeHeaders) {
        if (routeHeaders == null) {
            return;
        }
        event.setRequestedModel(routeHeaders.requestedModel());
        event.setRouteStrategy(routeHeaders.strategy());
        event.setRouteComplexity(routeHeaders.complexity());
        event.setRouteLatencyMs((int) Math.min(Integer.MAX_VALUE, Math.max(0L, routeHeaders.routeLatencyMs())));
    }

    public String mediaPreview(AdapterExchange.Request request) {
        JSONObject preview = new JSONObject();
        preview.put("operation", request.operation().name());
        if (request instanceof AdapterExchange.MultipartRequest multipart) {
            preview.put("filename", multipart.filename());
            preview.put("mime", multipart.fileType().toString());
            preview.put("bytes", multipart.file().length);
        } else if (request instanceof AdapterExchange.JsonRequest json) {
            preview.put("voice", json.body().getString("voice"));
            preview.put("format", json.body().getString("response_format"));
            preview.put("inputLength", json.body().getString("input") == null
                    ? 0 : json.body().getString("input").length());
        }
        return JSON.toJSONString(preview);
    }

    public JSONObject parseResponseEnvelope(String response) {
        if (!StringUtils.hasText(response)) {
            return null;
        }
        try {
            return JSON.parseObject(response);
        } catch (Exception e) {
            log.debug("[llm-forward] 解析响应 envelope 失败: {}", e.getMessage());
            return null;
        }
    }

    private String boundedAudit(String value, ModelOperation operation) {
        if (value == null) {
            return null;
        }
        if (operation == ModelOperation.IMAGE_GENERATION && value.contains("b64_json")) {
            try {
                JSONObject json = JSON.parseObject(value);
                if (json != null && json.getJSONArray("data") != null) {
                    for (Object item : json.getJSONArray("data")) {
                        if (item instanceof JSONObject image && image.containsKey("b64_json")) {
                            image.put("b64_json", "[redacted]");
                        }
                    }
                    value = JSON.toJSONString(json);
                }
            } catch (RuntimeException ignored) {
                return "[unavailable]";
            }
        }
        return value.length() > AUDIT_MAX_LENGTH ? value.substring(0, AUDIT_MAX_LENGTH) : value;
    }

    private void publishEventSafely(DomainEvent event) {
        try {
            eventPublisher.publish(event);
        } catch (Exception e) {
            // 审计和用量消息均为旁路持久化，投递异常不得影响主转发链路。
            log.warn("[llm-forward] 领域事件投递失败: eventType={}, eventId={}",
                    event.eventType(), event.getEventId(), e);
        }
    }
}
