package com.yonagi.verse.modules.llm.api;

/**
 * 同步转发结果（包含上游响应正文与可选智能路由响应头元数据）。
 *
 * @param body         上游响应 JSON 正文
 * @param routeHeaders 智能路由响应头元数据（固定模型调用为 {@code null}）
 */
public record ForwardResult(
        /** 上游响应 JSON 正文。 */
        String body,
        /** 智能路由响应头元数据（非路由调用为空）。 */
        RouteResponseHeaders routeHeaders
) {
}
