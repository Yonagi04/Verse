package com.yonagi.verse.modules.llm.api;

/**
 * 转发请求携带的可选智能路由控制头快照。
 *
 * @param strategyHeader 请求头 {@code X-Verse-Route-Strategy} 原始值（可空）
 * @param sessionId      请求头 {@code X-Verse-Session-Id} 原始值（可空）
 */
public record RouteRequestOptions(
        /** 可选策略覆盖头（BALANCED / COST_FIRST / QUALITY_FIRST / LATENCY_FIRST）。 */
        String strategyHeader,
        /** 可选多轮会话粘性标识。 */
        String sessionId
) {

    /** 无任何路由请求头时的空选项实例。 */
    public static final RouteRequestOptions EMPTY = new RouteRequestOptions(null, null);

    /** 构造标准化非空选项实例。 */
    public static RouteRequestOptions of(String strategyHeader, String sessionId) {
        if ((strategyHeader == null || strategyHeader.isBlank())
                && (sessionId == null || sessionId.isBlank())) {
            return EMPTY;
        }
        return new RouteRequestOptions(
                strategyHeader == null ? null : strategyHeader.trim(),
                sessionId == null ? null : sessionId.trim());
    }
}
