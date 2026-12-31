package com.yonagi.verse.modules.llm.domain.routing;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 Java 语义原型 Top-K 温度缩放 Softmax 投票打分器。
 *
 * <p>严格保证胜出档位对齐不变量：输出用于门控与展示的 {@code matchedAnchor} 与 {@code topSimilarity}
 * 均取自 Top-K 投票中<strong>属于最终胜出档位 {@code semanticTier}</strong> 的最高相似度锚点，
 * 避免落败类 Top-1 锚点与胜出类错配。</p>
 */
@Component
public class SemanticPrototypeScorer {

    private static final double MIN_NORM_EPSILON = 1.0E-9D;

    /**
     * 对已 L2 归一化的查询向量与预编码锚点列表执行 Top-K 加权余弦投票。
     *
     * @param queryVector 查询归一化向量（只读）
     * @param anchors     预编码归一化锚点列表
     * @param topK        参与投票的最高相似度锚点数（>= 1）
     * @param temperature Softmax 温度系数（> 0）
     * @return 不可变语义打分结果（异常/空集/全非正相似度时返回 {@code abstained=true}）
     */
    public SemanticScoreOutcome score(float[] queryVector,
                                      List<SemanticAnchor> anchors,
                                      int topK,
                                      double temperature) {
        if (queryVector == null || queryVector.length == 0 || anchors == null || anchors.isEmpty()) {
            return SemanticScoreOutcome.abstainResult();
        }
        int safeK = Math.max(1, topK);
        double safeTemp = Double.isFinite(temperature) && temperature > 0.0D ? temperature : 0.10D;

        List<ScoredAnchor> positive = new ArrayList<>(anchors.size());
        for (SemanticAnchor anchor : anchors) {
            if (anchor == null || anchor.normalizedVector() == null
                    || anchor.normalizedVector().length != queryVector.length) {
                continue;
            }
            if (!Double.isFinite(anchor.weight()) || anchor.weight() <= 0.0D) {
                continue;
            }
            double sim = dotProduct(queryVector, anchor.normalizedVector());
            if (Double.isFinite(sim) && sim > 0.0D) {
                positive.add(new ScoredAnchor(anchor, Math.min(1.0D, sim)));
            }
        }
        if (positive.isEmpty()) {
            return SemanticScoreOutcome.abstainResult();
        }

        positive.sort(Comparator.comparingDouble(ScoredAnchor::similarity).reversed()
                .thenComparing(sa -> sa.anchor().id()));
        int k = Math.min(safeK, positive.size());
        List<ScoredAnchor> topList = positive.subList(0, k);
        double maxSim = topList.getFirst().similarity();

        EnumMap<ComplexityTier, Double> tierWeights = new EnumMap<>(ComplexityTier.class);
        EnumMap<TaskDomain, Double> domainWeights = new EnumMap<>(TaskDomain.class);
        double totalWeight = 0.0D;
        for (ScoredAnchor item : topList) {
            double w = item.anchor().weight() * Math.exp((item.similarity() - maxSim) / safeTemp);
            if (!Double.isFinite(w) || w <= 0.0D) {
                continue;
            }
            tierWeights.merge(item.anchor().tier(), w, Double::sum);
            domainWeights.merge(item.anchor().domain(), w, Double::sum);
            totalWeight += w;
        }
        if (totalWeight <= 0.0D || !Double.isFinite(totalWeight) || tierWeights.isEmpty()) {
            return SemanticScoreOutcome.abstainResult();
        }

        // 确定复杂度胜出档位与次高档位（同票优先高档位，遵循误判不对称原则）
        ComplexityTier winningTier = null;
        double top1TierProb = -1.0D;
        double top2TierProb = 0.0D;
        for (Map.Entry<ComplexityTier, Double> entry : tierWeights.entrySet()) {
            double prob = entry.getValue() / totalWeight;
            if (prob > top1TierProb
                    || (Math.abs(prob - top1TierProb) <= MIN_NORM_EPSILON
                    && winningTier != null && entry.getKey().level() > winningTier.level())) {
                if (top1TierProb >= 0.0D) {
                    top2TierProb = Math.max(top2TierProb, top1TierProb);
                }
                top1TierProb = prob;
                winningTier = entry.getKey();
            } else if (prob > top2TierProb) {
                top2TierProb = prob;
            }
        }
        double margin = Math.max(0.0D, top1TierProb - top2TierProb);

        // 确定胜出任务领域
        TaskDomain winningDomain = TaskDomain.GENERAL;
        double topDomainProb = -1.0D;
        for (Map.Entry<TaskDomain, Double> entry : domainWeights.entrySet()) {
            double prob = entry.getValue() / totalWeight;
            if (prob > topDomainProb) {
                topDomainProb = prob;
                winningDomain = entry.getKey();
            }
        }

        // 胜出档位内最高相似度锚点（杜绝落败类 Top-1 与胜出类错配）
        ScoredAnchor matchedTierAnchor = null;
        double winningDomainMaxSim = 0.0D;
        for (ScoredAnchor item : topList) {
            if (matchedTierAnchor == null && item.anchor().tier() == winningTier) {
                matchedTierAnchor = item;
            }
            if (item.anchor().domain() == winningDomain && item.similarity() > winningDomainMaxSim) {
                winningDomainMaxSim = item.similarity();
            }
        }
        if (matchedTierAnchor == null) {
            return SemanticScoreOutcome.abstainResult();
        }

        return new SemanticScoreOutcome(
                false,
                winningTier,
                winningDomain,
                matchedTierAnchor.similarity(),
                top1TierProb,
                margin,
                winningDomainMaxSim,
                topDomainProb,
                matchedTierAnchor.anchor().id(),
                matchedTierAnchor.anchor().category());
    }

    /**
     * 对输入原始向量执行 L2 归一化并返回新数组；零向量或含非有限数时返回 {@code null}。
     */
    public static float[] l2Normalize(float[] raw) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        double sumSq = 0.0D;
        for (float v : raw) {
            if (!Float.isFinite(v)) {
                return null;
            }
            sumSq += (double) v * (double) v;
        }
        double norm = Math.sqrt(sumSq);
        if (norm < MIN_NORM_EPSILON || !Double.isFinite(norm)) {
            return null;
        }
        float[] out = new float[raw.length];
        for (int i = 0; i < raw.length; i++) {
            out[i] = (float) (raw[i] / norm);
        }
        return out;
    }

    private static double dotProduct(float[] a, float[] b) {
        double sum = 0.0D;
        for (int i = 0; i < a.length; i++) {
            sum += (double) a[i] * (double) b[i];
        }
        return sum;
    }

    private record ScoredAnchor(SemanticAnchor anchor, double similarity) {
    }

    /** 语义原型投票输出快照。 */
    public record SemanticScoreOutcome(
            /** 是否因无有效正相似度锚点而弃权。 */
            boolean abstained,
            /** 胜出复杂度档位（弃权时为空）。 */
            ComplexityTier semanticTier,
            /** 胜出任务领域（弃权时为空）。 */
            TaskDomain semanticDomain,
            /** 胜出档位内最高锚点余弦相似度（0~1）。 */
            double topSimilarity,
            /** 胜出档位 Top-K Softmax 投票概率（0~1）。 */
            double tierProbability,
            /** 前两名档位投票概率差值（0~1）。 */
            double margin,
            /** 胜出领域内最高锚点余弦相似度（0~1）。 */
            double domainSimilarity,
            /** 胜出领域 Top-K Softmax 投票概率（0~1）。 */
            double domainProbability,
            /** 胜出档位最相似锚点标识（弃权时为空）。 */
            String matchedAnchorId,
            /** 胜出档位最相似锚点中文类目名（弃权时为空）。 */
            String matchedAnchorCategory) {

        public static SemanticScoreOutcome abstainResult() {
            return new SemanticScoreOutcome(true, null, null, 0.0D, 0.0D, 0.0D, 0.0D, 0.0D, null, null);
        }
    }
}
