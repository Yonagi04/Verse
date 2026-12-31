package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 请求复杂度与领域分类结果（包含生效分类来源、耗时与可选语义原型洞察）。
 *
 * @param tier              最终复杂度档位（已含低置信保守升档或结构硬地板）
 * @param domain            判定的任务主领域
 * @param rawScore          原始复杂度积分（0~100）
 * @param confidence        分类置信度（0.0~1.0）
 * @param escalated         是否触发了边界低置信保守升档
 * @param source            实际生效的分类来源或降级原因
 * @param classifyLatencyMs 复杂度分类阶段耗时（毫秒）
 * @param semantic          可选语义原型诊断信息（仅语义参与或 Dry-Run 观测时非空）
 */
public record ComplexityAssessment(
        /** 最终复杂度档位。 */
        ComplexityTier tier,
        /** 任务主领域。 */
        TaskDomain domain,
        /** 原始复杂度积分（0~100）。 */
        int rawScore,
        /** 分类置信度（0.0~1.0）。 */
        double confidence,
        /** 是否因低置信度保守升档。 */
        boolean escalated,
        /** 分类生效来源或降级原因。 */
        ClassificationSource source,
        /** 分类耗时（毫秒）。 */
        long classifyLatencyMs,
        /** 可选语义原型诊断信息（可空）。 */
        SemanticDiagnostic semantic
) {

    public ComplexityAssessment {
        if (source == null) {
            source = ClassificationSource.HEURISTIC;
        }
        if (classifyLatencyMs < 0L) {
            classifyLatencyMs = 0L;
        }
    }

    /** 兼容既有 5 参构造器（默认来源为 {@link ClassificationSource#HEURISTIC}）。 */
    public ComplexityAssessment(ComplexityTier tier,
                                TaskDomain domain,
                                int rawScore,
                                double confidence,
                                boolean escalated) {
        this(tier, domain, rawScore, confidence, escalated, ClassificationSource.HEURISTIC, 0L, null);
    }

    /** 语义原型评估诊断信息（用于 Dry-Run 双跑对比与 PlayGround 决策透出）。 */
    public record SemanticDiagnostic(
            /** 是否仅作旁路对比观测、未参与最终路由决策（SHADOW_COMPARE 下为 true）。 */
            boolean observedOnly,
            /** 纯规则基线判定的终态档位。 */
            ComplexityTier heuristicTier,
            /** 纯规则基线判定的任务领域。 */
            TaskDomain heuristicDomain,
            /** 语义原型判定的复杂度档位（弃权时可空）。 */
            ComplexityTier semanticTier,
            /** 语义原型判定的任务领域（弃权时可空）。 */
            TaskDomain semanticDomain,
            /** 语义档位是否与规则档位一致。 */
            boolean agreedWithHeuristic,
            /** 胜出档位内最相似锚点余弦相似度（0~1）。 */
            double topSimilarity,
            /** 胜出档位 Top-K 投票概率（0~1）。 */
            double tierProbability,
            /** 前两名档位投票概率差值（0~1）。 */
            double margin,
            /** 胜出档位最相似锚点标识（可空）。 */
            String matchedAnchorId,
            /** 胜出档位最相似锚点中文类目名（可空）。 */
            String matchedAnchorCategory,
            /** 是否因低于最低相似度门槛弃权。 */
            boolean abstained) {
    }
}
