package com.yonagi.verse.modules.llm.api;

import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

/**
 * PlayGround 工作台智能路由流式转发序言结果。
 *
 * <p>携带已锁定唯一实际模型的惰性上游 SSE 流、可观测路由决策快照，以及用于异常/并发取消早退时
 * 立即释放 {@code WAITING_SUBSCRIPTION} 预算占位的幂等回调 {@link #abandonIfUnsubscribed()}。</p>
 */
public record PlaygroundAutoStreamResult(
        /** 惰性上游 SSE 事件流（仅允许订阅一次）。 */
        Flux<ServerSentEvent<String>> stream,
        /** 序言阶段锁定的完整智能路由决策快照。 */
        PlaygroundRouteDecision decision,
        /** 幂等释放回调：若流尚未进入 {@code subscribe}，立即释放预算占位防止滞留 {@code RUNNING}。 */
        Runnable abandonIfUnsubscribed) {
}
