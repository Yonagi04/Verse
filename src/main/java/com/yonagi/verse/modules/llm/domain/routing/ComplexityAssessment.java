package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 请求复杂度与领域分类结果。
 *
 * @param tier       最终复杂度档位（已含低置信保守升档）
 * @param domain     判定的任务主领域
 * @param rawScore   原始复杂度积分（0~100）
 * @param confidence 分类置信度（0.0~1.0）
 * @param escalated  是否触发了边界低置信保守升档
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
        boolean escalated
) {
}
