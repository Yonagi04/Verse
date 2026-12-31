package com.yonagi.verse.modules.llm.domain.routing;

import org.springframework.stereotype.Component;

/**
 * Phase 1 规则与结构特征启发式复杂度分类器（纯内存计算，耗时 &lt; 1ms）。
 *
 * <p>遵循误判不对称原则：边界低置信区间自动向高一档保守升档，避免将复杂问题误发给低能力模型。</p>
 */
@Component
public class HeuristicComplexityClassifier implements ComplexityClassifier {

    private static final int L1_UPPER = 25;
    private static final int L2_UPPER = 55;
    private static final int L3_UPPER = 80;
    private static final int BOUNDARY_MARGIN = 5;
    private static final double DEFAULT_ESCALATION_THRESHOLD = 0.65D;

    @Override
    public ComplexityAssessment classify(RequestProfile profile) {
        return classify(profile, DEFAULT_ESCALATION_THRESHOLD);
    }

    @Override
    public ComplexityAssessment classify(RequestProfile profile, double escalationThreshold) {
        return assessDetail(profile, escalationThreshold).finalAssessment();
    }

    /**
     * 返回包含低置信升档前基线档位、原始分值与终态结果的完整启发式诊断，供混合分类器无重复逻辑地执行融合。
     *
     * @param profile             请求特征快照
     * @param escalationThreshold 触发保守升档的置信度阈值（0.0~1.0）
     * @return 启发式评估明细
     */
    public AssessmentDetail assessDetail(RequestProfile profile, double escalationThreshold) {
        double safeThreshold = Double.isFinite(escalationThreshold)
                ? Math.max(0.0D, Math.min(1.0D, escalationThreshold))
                : DEFAULT_ESCALATION_THRESHOLD;
        TaskDomain domain = resolveDomain(profile);

        // 显式要求中/高推理力度或高强度数学/证明信号直接归入 L4_REASONING
        if (profile.explicitReasoningEffort() || profile.reasoningSignalScore() >= 55) {
            int score = Math.min(100, Math.max(88, computeScore(profile)));
            ComplexityAssessment assessment = new ComplexityAssessment(
                    ComplexityTier.L4_REASONING, TaskDomain.REASONING, score, 0.90D, false);
            return new AssessmentDetail(
                    ComplexityTier.L4_REASONING, ComplexityTier.L4_REASONING,
                    TaskDomain.REASONING, score, 0.90D, false, assessment);
        }

        int score = computeScore(profile);
        ComplexityTier baseTier = mapScoreToTier(score);

        // 多步工具回调或重度代码长上下文至少归入 L3_COMPLEX
        if ((profile.hasToolRoleHistory() || profile.toolCount() >= 3
                || (profile.codeSignalScore() >= 60 && profile.estimatedInputTokens() >= 1_500L))
                && baseTier.level() < ComplexityTier.L3_COMPLEX.level()) {
            baseTier = ComplexityTier.L3_COMPLEX;
            score = Math.max(score, 65);
        }

        double confidence = computeConfidence(score, baseTier, profile);
        boolean escalated = false;
        ComplexityTier finalTier = baseTier;
        if (confidence < safeThreshold && baseTier != ComplexityTier.L4_REASONING) {
            finalTier = baseTier.escalateOne();
            escalated = true;
        }
        ComplexityAssessment assessment = new ComplexityAssessment(finalTier, domain, score, confidence, escalated);
        return new AssessmentDetail(baseTier, finalTier, domain, score, confidence, escalated, assessment);
    }

    /** 启发式分类升档前基线与终态明细。 */
    public record AssessmentDetail(
            /** 保守升档前的规则基线档位。 */
            ComplexityTier baseTier,
            /** 含低置信保守升档后的终态档位。 */
            ComplexityTier finalTier,
            /** 规则判定的任务主领域。 */
            TaskDomain domain,
            /** 规则原始积分（0~100）。 */
            int rawScore,
            /** 规则判定置信度（0~1）。 */
            double baseConfidence,
            /** 规则阶段是否触发了保守升档。 */
            boolean escalated,
            /** 等价终态 {@link ComplexityAssessment}。 */
            ComplexityAssessment finalAssessment) {
    }

    private TaskDomain resolveDomain(RequestProfile profile) {
        if (profile.explicitReasoningEffort() || profile.reasoningSignalScore() >= 45) {
            return TaskDomain.REASONING;
        }
        if (profile.codeSignalScore() >= 40) {
            return TaskDomain.CODING;
        }
        return TaskDomain.GENERAL;
    }

    private int computeScore(RequestProfile profile) {
        int score = 0;

        // 1. 输入 Token 规模（最高 30 分）
        long tokens = profile.estimatedInputTokens();
        if (tokens >= 8_000L) {
            score += 30;
        } else if (tokens >= 2_000L) {
            score += 22;
        } else if (tokens >= 300L) {
            score += 12;
        } else {
            score += 4;
        }

        // 2. 多轮对话深度与系统提示词复杂度（最高 20 分）
        if (profile.turnCount() >= 6) {
            score += 12;
        } else if (profile.turnCount() >= 3) {
            score += 7;
        } else if (profile.turnCount() >= 2) {
            score += 3;
        }
        if (profile.systemPromptLength() >= 1_500) {
            score += 8;
        } else if (profile.systemPromptLength() >= 400) {
            score += 4;
        }

        // 3. 工具编排、结构化输出、多模态与长输出期望（最高 25 分）
        if (profile.toolCount() >= 3) {
            score += 15;
        } else if (profile.toolCount() >= 1) {
            score += 8;
        }
        if (profile.hasToolRoleHistory()) {
            score += 8;
        }
        if (profile.requiredTags().contains(RequestFeatureExtractor.TAG_STRUCTURED_OUTPUT)) {
            score += 6;
        }
        if (profile.hasMultimodalContent()) {
            score += 8;
        }
        if (profile.requestedMaxOutputTokens() != null && profile.requestedMaxOutputTokens() >= 4_000L) {
            score += 8;
        }

        // 4. 代码与推理语义特征（最高 40 分）
        score += (int) Math.round(profile.codeSignalScore() * 0.35D);
        score += (int) Math.round(profile.reasoningSignalScore() * 0.45D);

        return Math.min(100, Math.max(0, score));
    }

    private ComplexityTier mapScoreToTier(int score) {
        if (score <= L1_UPPER) {
            return ComplexityTier.L1_SIMPLE;
        }
        if (score <= L2_UPPER) {
            return ComplexityTier.L2_MODERATE;
        }
        if (score <= L3_UPPER) {
            return ComplexityTier.L3_COMPLEX;
        }
        return ComplexityTier.L4_REASONING;
    }

    private double computeConfidence(int score, ComplexityTier baseTier, RequestProfile profile) {
        if (profile.codeSignalScore() >= 70 || profile.reasoningSignalScore() >= 50) {
            return 0.88D;
        }
        if (baseTier == ComplexityTier.L4_REASONING) {
            return 0.85D;
        }
        // 仅衡量当前档位距离其上界下方的边缘区间（[20..25]、[50..55]、[75..80]），保证分值到最终档位严格单调非递减。
        int upperBound = switch (baseTier) {
            case L1_SIMPLE -> L1_UPPER;
            case L2_MODERATE -> L2_UPPER;
            case L3_COMPLEX -> L3_UPPER;
            case L4_REASONING -> 100;
        };
        int distToUpper = Math.max(0, upperBound - score);
        if (distToUpper <= BOUNDARY_MARGIN) {
            return 0.58D;
        }
        if (distToUpper <= BOUNDARY_MARGIN * 2) {
            return 0.75D;
        }
        return 0.85D;
    }
}
