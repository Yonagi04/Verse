package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 四维多目标整数百分比权重值对象（避免浮点求和精度误差）。
 *
 * @param capability   能力维度权重（0~100）
 * @param cost         成本维度权重（0~100）
 * @param latency      延迟维度权重（0~100）
 * @param availability 可用性维度权重（0~100）
 */
public record RouteWeights(
        /** 能力维度权重百分比。 */
        int capability,
        /** 成本维度权重百分比。 */
        int cost,
        /** 延迟维度权重百分比。 */
        int latency,
        /** 可用性维度权重百分比。 */
        int availability
) {

    /** 权重百分比之和必须严格等于 100。 */
    public static final int TOTAL_WEIGHT = 100;

    public RouteWeights {
        if (capability < 0 || cost < 0 || latency < 0 || availability < 0
                || capability + cost + latency + availability != TOTAL_WEIGHT) {
            throw new IllegalArgumentException("四维路由权重必须为非负整数且之和等于 100");
        }
    }
}
