package com.yonagi.verse.modules.llm.api;

import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

/**
 * 流式转发结果（包含惰性上游 SSE 流与序言阶段已锁定的智能路由响应头元数据）。
 *
 * @param stream       上游 SSE 事件流
 * @param routeHeaders 智能路由响应头元数据（固定模型调用为 {@code null}）
 */
public record StreamForwardResult(
        /** 上游 SSE 事件流。 */
        Flux<ServerSentEvent<String>> stream,
        /** 智能路由响应头元数据（非路由调用为空）。 */
        RouteResponseHeaders routeHeaders
) {
}
