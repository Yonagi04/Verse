package com.yonagi.verse.modules.llm.service;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.BudgetInvocationMode;
import com.yonagi.verse.modules.llm.api.ChatMessage;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.InvocationSource;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.PlaygroundModelParameterPolicy;
import com.yonagi.verse.modules.llm.api.UpstreamCompletionProof;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.infra.config.LlmUpstreamProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.provider.ProviderAdapter;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import com.yonagi.verse.modules.usage.api.UsageNormalizerRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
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

    public Flux<ServerSentEvent<String>> chatCompletionStream(UserContext ctx, String body,
                                                              String requestId, Instant requestStartedAt) {
        // 同步序言：校验/解析/限流/熔断，任一失败抛异常 → controller 转 OpenAI JSON error（响应头未发）
        TenantSnapshot tenant = guard.requireTenant(ctx);
        String model = guard.requireModelAlias(body);
        LlmServiceDO service = modelResolver.resolve(tenant.tenantId(), model);
        return streamChatCore(ctx, tenant, service, body, requestId, requestStartedAt, InvocationSource.API_KEY);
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

    public Flux<ServerSentEvent<String>> responsesStream(UserContext ctx, String body,
                                                         String requestId, Instant requestStartedAt) {
        TenantSnapshot tenant = guard.requireTenant(ctx);
        String model = guard.requireModelAlias(body);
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
                service, requestBody, ModelOperation.RESPONSES, protocol);

        costBudgetService.begin(ctx, service.getServiceId(), requestId, requestStartedAt, BudgetInvocationMode.STREAM);
        try {
            costBudgetService.prepareStream(ctx, service.getServiceId(), requestId);
        } catch (RuntimeException rejected) {
            costBudgetService.noteFailure(requestId, "BUDGET_CHECK", guard.errorCode(rejected));
            costBudgetService.abandon(ctx, requestId);
            throw rejected;
        }
        AtomicBoolean subscribed = new AtomicBoolean();
        return Flux.defer(() -> {
            if (!subscribed.compareAndSet(false, true)) {
                return Flux.error(new IllegalStateException("stream already subscribed"));
            }
            try {
                costBudgetService.subscribe(requestId);
            } catch (RuntimeException rejected) {
                costBudgetService.abandon(ctx, requestId);
                return Flux.error(rejected);
            }
            AtomicBoolean firstEvent = new AtomicBoolean();
            AtomicBoolean receivedEvent = new AtomicBoolean();
            AtomicBoolean finalized = new AtomicBoolean();
            AtomicBoolean evidenceRecorded = new AtomicBoolean();
            AtomicReference<Long> attemptId = new AtomicReference<>();
            ResponsesStreamAccumulator terminal = new ResponsesStreamAccumulator();
            long start = requestStartedAt.toEpochMilli();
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
                            circuitBreaker.recordSuccess(serviceId);
                        }
                    })
                    .doOnComplete(() -> {
                        ResponsesStreamAccumulator.Snapshot snapshot = terminal.snapshot();
                        finalizeResponsesStreamOnce(finalized, ctx, tenant, service, rateCtx, requestBody,
                                requestId, start, snapshot, snapshot.status(),
                                UpstreamExecutionOutcome.UNKNOWN, attemptId.get());
                    })
                    .doOnCancel(() -> finalizeResponsesStreamOnce(finalized, ctx, tenant, service, rateCtx,
                            requestBody, requestId, start, terminal.snapshot(), LlmAuditEvent.STATUS_ABORTED,
                            UpstreamExecutionOutcome.UNKNOWN, attemptId.get()))
                    .doOnError(error -> {
                        costBudgetService.noteFailure(requestId, "UPSTREAM", guard.errorCode(error));
                        if (!firstEvent.get() && !finalized.get()) {
                            circuitBreaker.recordFailure(serviceId);
                        }
                        finalizeResponsesStreamOnce(finalized, ctx, tenant, service, rateCtx,
                                requestBody, requestId, start, terminal.snapshot(), LlmAuditEvent.STATUS_FAIL,
                                streamFailureOutcome(error, receivedEvent.get()), attemptId.get());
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

        boolean auditEnabled = Integer.valueOf(1).equals(tenant.auditEnabled())
                && tenant.entitlement().auditEnabled();

        costBudgetService.begin(ctx, service.getServiceId(), requestId, requestStartedAt, BudgetInvocationMode.STREAM);
        try {
            costBudgetService.prepareStream(ctx, service.getServiceId(), requestId);
        } catch (RuntimeException rejected) {
            costBudgetService.noteFailure(requestId, "BUDGET_CHECK", guard.errorCode(rejected));
            costBudgetService.abandon(ctx, requestId);
            throw rejected;
        }
        AtomicBoolean subscribed = new AtomicBoolean();
        // API 许可只能消费一次，避免冷 Flux 二次订阅重复执行上游。
        return Flux.defer(() -> {
            if (!subscribed.compareAndSet(false, true)) {
                return Flux.error(new IllegalStateException("stream already subscribed"));
            }
            try {
                costBudgetService.subscribe(requestId);
            } catch (RuntimeException rejected) {
                costBudgetService.abandon(ctx, requestId);
                return Flux.error(rejected);
            }
            long start = requestStartedAt.toEpochMilli();
            AtomicBoolean firstChunk = new AtomicBoolean(false);
            AtomicBoolean finalized = new AtomicBoolean(false);
            AtomicBoolean evidenceRecorded = new AtomicBoolean();
            AtomicReference<Long> attemptId = new AtomicReference<>();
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
                            circuitBreaker.recordSuccess(serviceId);
                        }
                    })
                    .doOnComplete(() -> finalizeStreamOnce(finalized, ctx, tenant, service, rateCtx, requestBody,
                            requestId, start, accumulator,
                            accumulator.failed() ? LlmAuditEvent.STATUS_FAIL : LlmAuditEvent.STATUS_SUCCESS,
                            accumulator.failed() ? LlmForwardErrorCodeEnum.FORWARD_FAILED.code() : null, source,
                            UpstreamExecutionOutcome.UNKNOWN, attemptId.get()))
                    .doOnCancel(() -> finalizeStreamOnce(finalized, ctx, tenant, service, rateCtx, requestBody,
                            requestId, start, accumulator, LlmAuditEvent.STATUS_ABORTED, null, source,
                            UpstreamExecutionOutcome.UNKNOWN, attemptId.get()))
                    .doOnError(e -> {
                        if (!firstChunk.get() && !finalized.get()) {
                            circuitBreaker.recordFailure(serviceId);
                        }
                        finalizeStreamOnce(finalized, ctx, tenant, service, rateCtx, requestBody, requestId,
                                start, accumulator, LlmAuditEvent.STATUS_FAIL, guard.errorCode(e), source,
                                streamFailureOutcome(e, firstChunk.get()), attemptId.get());
                    });
        });
    }

    private void finalizeStreamOnce(AtomicBoolean finalized, UserContext ctx, TenantSnapshot tenant,
                                    LlmServiceDO service, RateLimitContext rateCtx, String body,
                                    String requestId, long start, StreamResponseAccumulator accumulator,
                                    String status, String errorCode, InvocationSource source,
                                    UpstreamExecutionOutcome outcome, Long attemptId) {
        if (finalized.compareAndSet(false, true)) {
            costBudgetService.finalizing(requestId);
            finalizeStream(ctx, tenant, service, rateCtx, body, requestId, start, accumulator,
                    status, errorCode, source, outcome, attemptId);
        }
    }

    private void finalizeStream(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service,
                                RateLimitContext rateCtx, String body, String requestId,
                                long start, StreamResponseAccumulator accumulator,
                                String status, String errorCode, InvocationSource source,
                                UpstreamExecutionOutcome outcome, Long attemptId) {
        if (!LlmAuditEvent.STATUS_SUCCESS.equals(status)) {
            costBudgetService.noteFailure(requestId, "UPSTREAM",
                    errorCode == null ? LlmForwardErrorCodeEnum.FORWARD_FAILED.code() : errorCode);
        }
        var snapshot = accumulator.snapshot();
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
                usageSource, start, ModelOperation.CHAT_COMPLETIONS, source, resolvedOutcome, proof);
        usageAuditPublisher.publishAuditStream(ctx, tenant, service, body, response, requestId, start, usage, status,
                errorCode, source);
    }

    private void finalizeResponsesStreamOnce(AtomicBoolean finalized, UserContext ctx, TenantSnapshot tenant,
                                             LlmServiceDO service, RateLimitContext rateCtx,
                                             String body, String requestId, long start,
                                             ResponsesStreamAccumulator.Snapshot snapshot, String status,
                                             UpstreamExecutionOutcome outcome, Long attemptId) {
        if (!finalized.compareAndSet(false, true)) {
            return;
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
                source, start, ModelOperation.RESPONSES, InvocationSource.API_KEY, resolvedOutcome, proof);
        usageAuditPublisher.publishAudit(ctx, tenant, service, body, response == null ? null : response.toJSONString(),
                requestId, start, status, null, ModelOperation.RESPONSES);
    }

    private UpstreamExecutionOutcome streamFailureOutcome(Throwable error, boolean receivedEvent) {
        if (!receivedEvent && error instanceof UpstreamFailureException failure) {
            return failure.getExecutionOutcome();
        }
        return UpstreamExecutionOutcome.UNKNOWN;
    }
}
