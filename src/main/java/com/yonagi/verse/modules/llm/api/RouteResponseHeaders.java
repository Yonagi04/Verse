package com.yonagi.verse.modules.llm.api;

/**
 * 智能模型路由执行结果透出给 HTTP 响应头及审计/用量的元数据快照。
 *
 * @param requestedModel 原始请求模型别名（如 {@code auto} / {@code auto:cost}）
 * @param routedModel    实际执行模型在 Verse 中的服务别名（{@code t_llm_service.name}）
 * @param strategy       实际生效路由策略名称
 * @param complexity     判定的请求复杂度档位名称
 * @param routeLatencyMs 路由决策耗时（毫秒）
 * @param attempts       本次命中实际执行候选的序号（从 1 开始）
 */
public record RouteResponseHeaders(
        /** 原始请求模型别名。 */
        String requestedModel,
        /** 实际执行模型服务别名。 */
        String routedModel,
        /** 实际生效路由策略。 */
        String strategy,
        /** 判定的请求复杂度档位。 */
        String complexity,
        /** 路由决策耗时（毫秒）。 */
        long routeLatencyMs,
        /** 命中候选序号（从 1 开始）。 */
        int attempts
) {

    /** 实际路由模型服务别名响应头名。 */
    public static final String HEADER_ROUTED_MODEL = "X-Verse-Routed-Model";
    /** 请求/生效智能路由别名响应头名（如 auto / auto:cost / auto:coding）。 */
    public static final String HEADER_ROUTE_ALIAS = "X-Verse-Route-Alias";
    /** 生效策略响应头名。 */
    public static final String HEADER_ROUTE_STRATEGY = "X-Verse-Route-Strategy";
    /** 复杂度档位响应头名。 */
    public static final String HEADER_ROUTE_COMPLEXITY = "X-Verse-Route-Complexity";
    /** 路由决策耗时（毫秒）响应头名。 */
    public static final String HEADER_ROUTE_LATENCY_MS = "X-Verse-Route-Latency-Ms";
    /** 候选尝试序号响应头名。 */
    public static final String HEADER_ROUTE_ATTEMPTS = "X-Verse-Route-Attempts";

    /** 创建更新了实际命中模型与尝试次数的新快照（用于候选切换后同步最终归因）。 */
    public RouteResponseHeaders withActualExecution(String actualRoutedModel, int actualAttempts) {
        return new RouteResponseHeaders(requestedModel, actualRoutedModel, strategy,
                complexity, routeLatencyMs, actualAttempts);
    }
}
