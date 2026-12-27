package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 租户智能模型路由生效策略不可变快照。
 *
 * @param enabled                  是否启用智能路由
 * @param defaultStrategy          租户默认优化策略
 * @param customWeights            自定义四维权重（可空；为空时使用生效策略的默认权重）
 * @param sessionStickinessEnabled 是否开启多轮会话粘性
 * @param stickinessTtlSeconds     会话粘性 TTL（秒）
 * @param maxFailoverAttempts      单次请求最多尝试候选数（1~5）
 * @param unpricedModelPolicy      未定价模型成本评分策略
 * @param shadowModeEnabled        是否开启影子模式
 * @param version                  乐观锁版本号（无数据库行时为 0）
 * @param persisted                是否已存在数据库持久化记录
 */
public record RoutePolicyConfig(
        /** 是否启用智能路由。 */
        boolean enabled,
        /** 租户默认优化策略。 */
        RouteStrategy defaultStrategy,
        /** 自定义四维整数百分比权重（为空按策略默认）。 */
        RouteWeights customWeights,
        /** 是否启用多轮会话粘性。 */
        boolean sessionStickinessEnabled,
        /** 会话粘性 TTL（秒）。 */
        int stickinessTtlSeconds,
        /** 单次请求最多尝试候选数（1~5）。 */
        int maxFailoverAttempts,
        /** 未定价模型成本处理策略。 */
        UnpricedModelPolicy unpricedModelPolicy,
        /** 是否开启影子模式。 */
        boolean shadowModeEnabled,
        /** 并发乐观锁版本号。 */
        long version,
        /** 是否已在数据库持久化。 */
        boolean persisted
) {

    /** 默认会话粘性 TTL：30 分钟。 */
    public static final int DEFAULT_STICKINESS_TTL_SECONDS = 1800;
    /** 默认单次请求最多尝试候选数。 */
    public static final int DEFAULT_MAX_FAILOVER_ATTEMPTS = 3;

    /** 构造付费租户（STANDARD/PREMIUM）无显式策略行时的开箱默认策略（默认启用 BALANCED）。 */
    public static RoutePolicyConfig defaultConfig(boolean defaultEnabled) {
        return new RoutePolicyConfig(
                defaultEnabled,
                RouteStrategy.BALANCED,
                null,
                true,
                DEFAULT_STICKINESS_TTL_SECONDS,
                DEFAULT_MAX_FAILOVER_ATTEMPTS,
                UnpricedModelPolicy.MEDIAN_FALLBACK,
                false,
                0L,
                false
        );
    }

    /**
     * 解析本次请求最终生效策略及对应四维权重。
     *
     * <p>若请求显式指定了不同于默认策略的覆盖策略（如 {@code auto:cost} 或请求头），使用覆盖策略的预设权重；
     * 若未显式覆盖且管理员配置了自定义权重，使用自定义权重。</p>
     */
    public RouteWeights resolveWeights(RouteStrategy effectiveStrategy, boolean explicitlyOverridden) {
        if (!explicitlyOverridden && customWeights != null) {
            return customWeights;
        }
        return effectiveStrategy.defaultWeights();
    }
}
