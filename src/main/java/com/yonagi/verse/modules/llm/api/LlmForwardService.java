package com.yonagi.verse.modules.llm.api;

import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.infra.provider.AdapterExchange;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

import java.time.Instant;

import java.util.List;

/**
 * LLM 转发服务 — 编排鉴权后的转发主链路（解析模型 → 解密 → 上游调用 → 记录 Token）。
 *
 * @author Yonagi
 */
public interface LlmForwardService {

    /**
     * 处理一次 chat/completions 转发请求。
     *
     * @param ctx       当前请求上下文（含 userId/tenantId/apiKeyId）
     * @param body      原始请求体（OpenAI 兼容 JSON）
     * @param requestId 请求追踪 ID
     * @return 上游响应体（OpenAI 兼容格式，含 usage）
     */
    String chatCompletion(UserContext ctx, String body, String requestId, Instant requestStartedAt);

    /** 合并前仍执行完整身份、租户、能力与预算校验。 */
    default void preflight(UserContext ctx, ModelOperation operation, String body) { }

    /** 支持携带智能路由控制头的前置校验（默认回退至无头重载以保持既有单测 Mock 兼容）。 */
    default void preflight(UserContext ctx, ModelOperation operation, String body, RouteRequestOptions options) {
        preflight(ctx, operation, body);
    }

    /** 按显式能力绑定转发非流式 JSON 操作。 */
    default String jsonCompletion(UserContext ctx, ModelOperation operation, String body,
                                  String requestId, Instant requestStartedAt) {
        throw new UnsupportedOperationException("operation unavailable");
    }

    /** 执行非流式 Chat Completions 并携带可选智能路由响应头元数据。 */
    default ForwardResult chatCompletionWithHeaders(UserContext ctx, String body, RouteRequestOptions options,
                                                    String requestId, Instant requestStartedAt) {
        return new ForwardResult(chatCompletion(ctx, body, requestId, requestStartedAt), null);
    }

    /** 执行非流式 JSON 操作并携带可选智能路由响应头元数据。 */
    default ForwardResult jsonCompletionWithHeaders(UserContext ctx, ModelOperation operation, String body,
                                                    RouteRequestOptions options, String requestId,
                                                    Instant requestStartedAt) {
        return new ForwardResult(jsonCompletion(ctx, operation, body, requestId, requestStartedAt), null);
    }

    /** Responses 保留原始命名 SSE 事件。 */
    default Flux<ServerSentEvent<String>> responsesStream(UserContext ctx, String body,
                                                           String requestId, Instant requestStartedAt) {
        throw new UnsupportedOperationException("responses stream unavailable");
    }

    /** 流式 Responses 转发并携带序言阶段锁定的智能路由响应头元数据。 */
    default StreamForwardResult responsesStreamWithHeaders(UserContext ctx, String body,
                                                           RouteRequestOptions options,
                                                           String requestId, Instant requestStartedAt) {
        return new StreamForwardResult(responsesStream(ctx, body, requestId, requestStartedAt), null);
    }

    /** 音频能力使用有类型的 multipart/JSON 输入与二进制输出。 */
    default AdapterExchange.Result media(UserContext ctx, ModelOperation operation, String modelAlias,
                                         AdapterExchange.Request request, String requestId,
                                         Instant requestStartedAt) {
        throw new UnsupportedOperationException("media unavailable");
    }

    /**
     * 处理一次流式（stream=true）chat/completions 转发请求，返回上游 SSE 事件流。
     *
     * @param ctx       当前请求上下文（含 userId/tenantId/apiKeyId）
     * @param body      原始请求体（OpenAI 兼容 JSON，stream=true）
     * @param requestId 请求追踪 ID
     * @return 上游 SSE 事件流（惰性，订阅时才连上游）
     */
    Flux<ServerSentEvent<String>> chatCompletionStream(UserContext ctx, String body,
                                                        String requestId, Instant requestStartedAt);

    /** 流式 Chat Completions 转发并携带序言阶段锁定的智能路由响应头元数据。 */
    default StreamForwardResult chatCompletionStreamWithHeaders(UserContext ctx, String body,
                                                                RouteRequestOptions options,
                                                                String requestId, Instant requestStartedAt) {
        return new StreamForwardResult(chatCompletionStream(ctx, body, requestId, requestStartedAt), null);
    }

    /** 受信任的 PlayGround 调用：按服务 ID 解析，消息只由会话服务组装。 */
    default Flux<ServerSentEvent<String>> playgroundChatStream(UserContext ctx, Long serviceId,
            List<ChatMessage> messages, String requestId, Instant requestStartedAt) {
        throw new UnsupportedOperationException("PlayGround stream unavailable");
    }

    /** 二期可信参数只允许 temperature、top_p 和 max_tokens。 */
    default Flux<ServerSentEvent<String>> playgroundChatStream(UserContext ctx, Long serviceId,
            List<ChatMessage> messages, java.util.Map<String, Object> parameters,
            String requestId, Instant requestStartedAt) {
        throw new UnsupportedOperationException("PlayGround configured stream unavailable");
    }

    /** 二期工作台智能路由流式转发：按路由别名动态选路并支持序言多候选安全切换。 */
    default PlaygroundAutoStreamResult playgroundAutoChatStream(UserContext ctx, String routeAlias,
            List<ChatMessage> messages, java.util.Map<String, Object> parameters,
            String requestId, Instant requestStartedAt) {
        throw new UnsupportedOperationException("PlayGround auto stream unavailable");
    }

    /**
     * 列出当前租户下启用的模型别名（OpenAI /models 兼容）。
     *
     * @param tenantId 租户 ID
     * @return 启用模型别名列表
     */
    List<String> listModels(Long tenantId);
}
