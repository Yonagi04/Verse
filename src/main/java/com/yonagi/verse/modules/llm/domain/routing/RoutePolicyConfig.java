package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 租户智能模型路由策略（默认全局 {@code auto} 策略行或自定义命名路由组）不可变快照。
 *
 * <p>三级开关语义：</p>
 * <ul>
 *     <li>对默认策略行（{@code routeAlias = "auto"}）：{@code enabled} 表示租户智能路由功能总开关，
 *     {@code defaultGroupEnabled} 表示默认 {@code auto} 组独立启停开关（关闭不影响自定义组）；</li>
 *     <li>对自定义命名路由组（{@code routeAlias = "auto:<slug>"}）：{@code enabled} 表示该自定义组独立启停开关，
 *     受租户总开关统一门控。</li>
 * </ul>
 *
 * @param policyId                 策略业务 ID（未落库时为空）
 * @param routeAlias               路由别名（{@code auto} 或 {@code auto:<slug>}）
 * @param displayName              自定义路由组展示名称（默认组为空）
 * @param description              自定义路由组说明（默认组为空）
 * @param enabled                  默认行时为租户智能路由总开关；自定义组时为该组启用开关
 * @param defaultGroupEnabled      默认 {@code auto} 组独立启停开关（自定义组恒为 {@code true}）
 * @param defaultStrategy          组默认优化策略
 * @param minQualityTier           最低能力档位保底（可空；仅支持 {@code L2_MODERATE} / {@code L3_COMPLEX}）
 * @param customWeights            自定义四维权重（可空；为空时使用生效策略的默认权重）
 * @param sessionStickinessEnabled 是否开启多轮会话粘性
 * @param stickinessTtlSeconds     会话粘性 TTL（秒）
 * @param maxFailoverAttempts      单次请求最多尝试候选数（1~5）
 * @param unpricedModelPolicy      未定价模型成本评分策略
 * @param shadowModeEnabled        是否开启影子模式（仅默认 {@code auto} 行有效）
 * @param version                  乐观锁版本号（无数据库行时为 0）
 * @param persisted                是否已存在数据库持久化记录
 */
public record RoutePolicyConfig(
        /** 策略唯一业务 ID（未落库时可空）。 */
        Long policyId,
        /** 路由别名（auto 或 auto:<slug>）。 */
        String routeAlias,
        /** 自定义路由组展示名称（可空）。 */
        String displayName,
        /** 自定义路由组说明（可空）。 */
        String description,
        /** 默认行：租户智能路由总开关；自定义组：本组启用开关。 */
        boolean enabled,
        /** 默认 auto 组独立启停开关（关闭不影响自定义组）。 */
        boolean defaultGroupEnabled,
        /** 组默认优化策略。 */
        RouteStrategy defaultStrategy,
        /** 最低能力档位保底（可空：L2_MODERATE / L3_COMPLEX）。 */
        ComplexityTier minQualityTier,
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
        /** 是否开启影子模式（仅默认 auto 行有效）。 */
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

    /** 兼容既有 10 参构造器（构造默认 {@code auto} 策略快照）。 */
    public RoutePolicyConfig(boolean enabled,
                             RouteStrategy defaultStrategy,
                             RouteWeights customWeights,
                             boolean sessionStickinessEnabled,
                             int stickinessTtlSeconds,
                             int maxFailoverAttempts,
                             UnpricedModelPolicy unpricedModelPolicy,
                             boolean shadowModeEnabled,
                             long version,
                             boolean persisted) {
        this(null, RouteAliasResolver.AUTO_ALIAS, null, null,
                enabled, true, defaultStrategy, null, customWeights,
                sessionStickinessEnabled, stickinessTtlSeconds, maxFailoverAttempts,
                unpricedModelPolicy, shadowModeEnabled, version, persisted);
    }

    /** 构造付费租户（STANDARD/PREMIUM）无显式策略行时的开箱默认策略（默认启用总开关与默认 auto 组）。 */
    public static RoutePolicyConfig defaultConfig(boolean defaultEnabled) {
        return new RoutePolicyConfig(
                null,
                RouteAliasResolver.AUTO_ALIAS,
                null,
                null,
                defaultEnabled,
                true,
                RouteStrategy.BALANCED,
                null,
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

    /** 判断当前策略快照是否为自定义命名路由组。 */
    public boolean isCustomGroup() {
        return routeAlias != null && !RouteAliasResolver.AUTO_ALIAS.equals(routeAlias);
    }

    /**
     * 解析本次请求最终生效策略及对应四维权重。
     *
     * <p>若请求显式指定了覆盖策略（如 {@code auto:cost} 或请求头 {@code X-Verse-Route-Strategy}），
     * 使用覆盖策略的预设权重；若未显式覆盖且管理员配置了自定义权重，使用组内自定义权重。</p>
     */
    public RouteWeights resolveWeights(RouteStrategy effectiveStrategy, boolean explicitlyOverridden) {
        if (!explicitlyOverridden && customWeights != null) {
            return customWeights;
        }
        return effectiveStrategy.defaultWeights();
    }
}
