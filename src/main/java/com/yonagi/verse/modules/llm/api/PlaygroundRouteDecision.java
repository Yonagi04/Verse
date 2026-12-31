package com.yonagi.verse.modules.llm.api;

import java.util.List;

/**
 * PlayGround 工作台智能路由实时决策快照（归属 {@code modules.llm.api} 供演练场持久化与 SSE 透出）。
 */
public record PlaygroundRouteDecision(
        /** 原始请求路由别名（如 {@code auto} / {@code auto:cost}）。 */
        String requestedModel,
        /** 本次实际生效策略（如 {@code BALANCED}）。 */
        String effectiveStrategy,
        /** 判定的任务复杂度档位（{@code L1_SIMPLE} ~ {@code L4_REASONING}）。 */
        String complexityTier,
        /** 判定的任务领域（{@code GENERAL} / {@code CODING} / {@code REASONING}）。 */
        String taskDomain,
        /** 分类置信度（0~1）。 */
        double confidence,
        /** 是否触发了低置信保守升档。 */
        boolean escalated,
        /** 路由决策耗时（毫秒）。 */
        long routeLatencyMs,
        /** 本次实际命中的候选序号（1 表示首选命中）。 */
        int attemptIndex,
        /** 实际锁定执行的模型服务业务 ID。 */
        Long actualServiceId,
        /** 实际锁定执行的模型服务别名。 */
        String actualModelAlias,
        /** 实际锁定执行的模型厂商标识。 */
        String actualProvider,
        /** 实际锁定执行的底层模型名称。 */
        String actualModelName,
        /** 归一化能力分（0~1）。 */
        double capabilityScore,
        /** 归一化成本分（0~1）。 */
        double costScore,
        /** 归一化延迟分（0~1）。 */
        double latencyScore,
        /** 归一化可用性分（0~1）。 */
        double availabilityScore,
        /** 最终综合得分。 */
        double totalScore,
        /** 预估单次费用（CNY 分，未定价时为空）。 */
        Double estimatedCostFen,
        /** 选中模型是否属于未配置定价（UNPRICED）。 */
        boolean unpriced,
        /** 是否触发了质量门槛放宽。 */
        boolean qualityGateRelaxed,
        /** 被硬过滤、质量门槛或工作台参数兼容淘汰的候选数量。 */
        int rejectedCount,
        /** 参与竞争的 Top-3 候选简表（含当前选中模型）。 */
        List<CandidateBrief> topCandidates) {

    /** 路由竞争 Top 候选简表项。 */
    public record CandidateBrief(
            /** 候选模型服务业务 ID。 */
            Long serviceId,
            /** 候选模型服务别名。 */
            String modelAlias,
            /** 候选厂商标识。 */
            String provider,
            /** 候选综合得分。 */
            double totalScore,
            /** 预估单次费用（CNY 分，未定价为空）。 */
            Double estimatedCostFen,
            /** 是否为本次最终选中执行的模型。 */
            boolean selected) {
    }
}
