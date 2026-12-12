package com.yonagi.verse.modules.llm.infra.provider;

import com.yonagi.verse.modules.llm.service.ForwardContext;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

/**
 * 协议适配接口 — 屏蔽上游 provider 协议差异（OpenAI / Anthropic / Gemini ...）。
 * 首期仅实现 OpenAI 兼容透传，其余 provider 在此预留扩展点。
 *
 * @author Yonagi
 */
public interface ProviderAdapter {

    /**
     * 转发一次请求并返回上游原始响应体（OpenAI 兼容格式）。
     *
     * @param ctx 转发上下文
     * @return 上游响应体字符串
     */
    String forward(ForwardContext ctx);

    /**
     * 转发一次流式请求（stream=true），返回上游 SSE 事件流。
     * Chat 协议仅凭真实结束事件转换出 [DONE]；普通 EOF 不能补发结束标记，
     * 已收到的用量应在转换时保留，以便失败或取消后结算已知费用。
     *
     * @param ctx 转发上下文
     * @return 上游 SSE 事件流（每个元素为解析后的事件，data 为原始字符串）
     */
    Flux<ServerSentEvent<String>> stream(ForwardContext ctx);
}
