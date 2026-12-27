package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 智能模型路由多目标优化策略枚举。
 */
public enum RouteStrategy {

    /** 默认均衡策略：综合兼顾能力、价格、延迟与可用性。 */
    BALANCED(35, 30, 20, 15),

    /** 成本优先策略：在满足任务质量门槛的前提下优先选择最低成本模型。 */
    COST_FIRST(20, 55, 10, 15),

    /** 质量优先策略：优先高能力与强推理模型，仅避开不可用与极慢节点。 */
    QUALITY_FIRST(60, 10, 10, 20),

    /** 极速优先策略：优先首字与端到端延迟最低的模型。 */
    LATENCY_FIRST(20, 15, 50, 15);

    private final RouteWeights defaultWeights;

    RouteStrategy(int capability, int cost, int latency, int availability) {
        this.defaultWeights = new RouteWeights(capability, cost, latency, availability);
    }

    /** 返回该策略的默认四维整数百分比权重（总和严格等于 100）。 */
    public RouteWeights defaultWeights() {
        return defaultWeights;
    }

    /** 严格忽略大小写解析策略枚举；非法字符串返回 {@code null}。 */
    public static RouteStrategy parseOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(java.util.Locale.ROOT);
        for (RouteStrategy strategy : values()) {
            if (strategy.name().equals(normalized)) {
                return strategy;
            }
        }
        return null;
    }
}
