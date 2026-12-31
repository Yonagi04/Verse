package com.yonagi.verse.modules.llm.domain.routing;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SemanticPrototypeScorerTest {

    private final SemanticPrototypeScorer scorer = new SemanticPrototypeScorer();

    @Test
    void alignsMatchedAnchorAndTopSimilarityWithWinningTierRatherThanLosingGlobalTop1() {
        // 查询向量 [1, 0]；全局 Top-1 为 L2(sim=0.76)，但 Top-2..5 均为 L3(sim=0.74, 0.73, 0.72, 0.71)
        // Top-K(K=5, temp=0.10) 投票后 L3 胜出，matchedAnchor 与 topSimilarity 必须取自胜出档位 L3（0.74）而非落败 L2（0.76）
        float[] query = new float[]{1.0F, 0.0F};
        List<SemanticAnchor> anchors = List.of(
                anchor("l2-top1", "常规对比", ComplexityTier.L2_MODERATE, TaskDomain.GENERAL, 0.76D),
                anchor("l3-best", "高并发架构", ComplexityTier.L3_COMPLEX, TaskDomain.CODING, 0.74D),
                anchor("l3-2", "并发锁", ComplexityTier.L3_COMPLEX, TaskDomain.CODING, 0.73D),
                anchor("l3-3", "排障", ComplexityTier.L3_COMPLEX, TaskDomain.CODING, 0.72D),
                anchor("l3-4", "重构", ComplexityTier.L3_COMPLEX, TaskDomain.CODING, 0.71D)
        );

        SemanticPrototypeScorer.SemanticScoreOutcome out = scorer.score(query, anchors, 5, 0.10D);

        assertFalse(out.abstained());
        assertEquals(ComplexityTier.L3_COMPLEX, out.semanticTier());
        assertEquals(TaskDomain.CODING, out.semanticDomain());
        assertEquals("l3-best", out.matchedAnchorId());
        assertEquals("高并发架构", out.matchedAnchorCategory());
        assertEquals(0.74D, out.topSimilarity(), 1.0E-4D);
        assertTrue(out.tierProbability() > 0.60D);
        assertTrue(out.margin() > 0.20D);
    }

    @Test
    void abstainsSafelyWhenAllSimilaritiesAreNonPositiveOrInputsEmpty() {
        float[] query = new float[]{1.0F, 0.0F};
        // 反向向量 sim = -1.0 -> 无任何正相似度锚点，必须安全弃权
        SemanticAnchor opposite = new SemanticAnchor(
                "neg-1", "反向", ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 1.0D, new float[]{-1.0F, 0.0F});

        SemanticPrototypeScorer.SemanticScoreOutcome res = scorer.score(query, List.of(opposite), 5, 0.10D);
        assertTrue(res.abstained());
        assertNull(res.semanticTier());
        assertNull(res.matchedAnchorId());

        assertTrue(scorer.score(null, List.of(opposite), 5, 0.10D).abstained());
        assertTrue(scorer.score(query, List.of(), 5, 0.10D).abstained());
    }

    @Test
    void l2NormalizeRejectsZeroAndNonFiniteVectors() {
        assertNull(SemanticPrototypeScorer.l2Normalize(new float[]{0.0F, 0.0F}));
        assertNull(SemanticPrototypeScorer.l2Normalize(new float[]{Float.NaN, 1.0F}));
        assertNull(SemanticPrototypeScorer.l2Normalize(new float[]{Float.POSITIVE_INFINITY, 1.0F}));

        float[] unit = SemanticPrototypeScorer.l2Normalize(new float[]{3.0F, 4.0F});
        assertNotNull(unit);
        assertEquals(0.6F, unit[0], 1.0E-5F);
        assertEquals(0.8F, unit[1], 1.0E-5F);
    }

    private static SemanticAnchor anchor(String id, String category, ComplexityTier tier,
                                         TaskDomain domain, double cosSim) {
        double sin = Math.sqrt(Math.max(0.0D, 1.0D - cosSim * cosSim));
        return new SemanticAnchor(id, category, tier, domain, 1.0D, new float[]{(float) cosSim, (float) sin});
    }
}
