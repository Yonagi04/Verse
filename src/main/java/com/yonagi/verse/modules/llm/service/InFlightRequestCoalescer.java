package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/**
 * 合并同一 API Key 下仍在执行的相同非流式请求，避免调用方超时重发造成重复上游调用、审计和计费。
 */
@Slf4j
@Component
public class InFlightRequestCoalescer {

    private final ConcurrentMap<RequestKey, InFlightRequest> inFlight = new ConcurrentHashMap<>();

    /**
     * 执行或复用一个仍在进行中的请求；首个请求结束后立即移除，不缓存历史响应。
     */
    public CoalescedResponse execute(UserContext context, String body, String requestId, Supplier<String> action) {
        return execute(context, ModelOperation.CHAT_COMPLETIONS, "application/json", body, requestId, action);
    }

    /** 仅对安全、有限的 JSON 请求合并；操作和媒体类型参与键计算。 */
    public CoalescedResponse execute(UserContext context, ModelOperation operation, String contentType,
                                     String body, String requestId, Supplier<String> action) {
        CoalescedResult<String> result = executeTyped(
                context, operation, contentType, "", body, requestId, action);
        return new CoalescedResponse(result.requestId(), result.payload());
    }

    /**
     * 泛型请求合并执行器：支持携带响应体及智能路由响应头等结构化载荷，并将规范化路由头指纹纳入合并键，
     * 保证不同策略头不误合并且并发合并方拿到与首发请求一致的 {@code X-Verse-Route-*} 响应头。
     */
    public <T> CoalescedResult<T> executeTyped(UserContext context,
                                               ModelOperation operation,
                                               String contentType,
                                               String routeHeaderFingerprint,
                                               String body,
                                               String requestId,
                                               Supplier<T> action) {
        if (operation == ModelOperation.IMAGE_GENERATION || operation == ModelOperation.SPEECH
                || operation == ModelOperation.TRANSCRIPTION || contentType == null
                || !contentType.toLowerCase(java.util.Locale.ROOT).endsWith("json")
                || body != null && body.length() > 1_048_576) {
            return new CoalescedResult<>(requestId, action.get());
        }
        if (context == null || context.getCurrentTenantId() == null || context.getApiKeyId() == null) {
            return new CoalescedResult<>(requestId, action.get());
        }

        RequestKey key = new RequestKey(
                context.getCurrentTenantId(),
                context.getApiKeyId(),
                operation,
                contentType,
                routeHeaderFingerprint == null ? "" : routeHeaderFingerprint,
                sha256(body == null ? "" : body)
        );
        InFlightRequest candidate = new InFlightRequest(requestId, new CompletableFuture<>());
        InFlightRequest existing = inFlight.putIfAbsent(key, candidate);
        if (existing != null) {
            log.info("[llm-forward] 合并重复的进行中请求: requestId={}, originalRequestId={}",
                    requestId, existing.requestId());
            return awaitTyped(existing);
        }

        try {
            T payload = action.get();
            candidate.response().complete(payload);
            return new CoalescedResult<>(requestId, payload);
        } catch (RuntimeException | Error e) {
            candidate.response().completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, candidate);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> CoalescedResult<T> awaitTyped(InFlightRequest request) {
        try {
            return new CoalescedResult<>(request.requestId(), (T) request.response().join());
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw e;
        }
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

    private record RequestKey(Long tenantId, Long apiKeyId, ModelOperation operation,
                              String contentType, String routeHeaderFingerprint, String bodyDigest) {
    }

    private record InFlightRequest(String requestId, CompletableFuture<Object> response) {
    }

    /** 合并后的响应及其原始请求追踪 ID。 */
    public record CoalescedResponse(String requestId, String body) {
    }

    /** 泛型合并结果（携带原始请求追踪 ID 与完整载荷）。 */
    public record CoalescedResult<T>(String requestId, T payload) {
    }
}
