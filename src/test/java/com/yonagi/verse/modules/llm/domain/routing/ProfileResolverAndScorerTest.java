package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.infra.routing.ModelCatalogRegistry;
import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricePeriodType;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProfileResolverAndScorerTest {

    private final ModelCatalogRegistry realCatalog = new ModelCatalogRegistry();
    private final ModelCapabilityProfileResolver profileResolver = new ModelCapabilityProfileResolver(realCatalog);
    private final MultiObjectiveRouteScorer scorer = new MultiObjectiveRouteScorer();

    @Test
    void resolvesThreeLayerPriorityTenantOverrideOverCatalogOverHeuristic() {
        // 1. 平台内置 YAML 先验目录命中
        RouteCandidateDescriptor deepseekR1 = descriptor(1L, "r1", "deepseek", "deepseek-reasoner",
                Set.of("reasoning"), null, null, null, null, 0);
        ModelCapabilityProfile catalogProfile = profileResolver.resolve(deepseekR1, null);
        assertEquals(ModelCapabilityProfile.SOURCE_CATALOG, catalogProfile.profileSource());
        assertEquals(4, catalogProfile.capabilityTier());
        assertTrue(catalogProfile.reasoningScore() >= 90);

        // 2. 租户显式覆写高于目录
        RouteCandidateDescriptor overridden = descriptor(2L, "r1-custom", "deepseek", "deepseek-reasoner",
                Set.of("reasoning"), 3, 77, 81, 79, 10);
        ModelCapabilityProfile overrideProfile = profileResolver.resolve(overridden, null);
        assertEquals(ModelCapabilityProfile.SOURCE_TENANT_OVERRIDE, overrideProfile.profileSource());
        assertEquals(3, overrideProfile.capabilityTier());
        assertEquals(77, overrideProfile.generalScore());
        assertEquals(81, overrideProfile.reasoningScore());
        assertEquals(10, overrideProfile.priorityBoost());

        // 3. 未知私有模型走启发式推断 + 价格分位提档
        RouteCandidateDescriptor privateModel = descriptor(3L, "corp-llm", "custom", "my-private-model-v1",
                Set.of(), null, null, null, null, 0);
        ModelCapabilityProfile heuristicHighPrice = profileResolver.resolve(privateModel, 0.90D);
        assertEquals(ModelCapabilityProfile.SOURCE_HEURISTIC, heuristicHighPrice.profileSource());
        assertEquals(3, heuristicHighPrice.capabilityTier());
    }

    @Test
    void qualityGateProtectsL4ReasoningFromCheapWeakModelWhileL1PicksCheapFastModel() {
        RouteCandidateDescriptor cheapMini = descriptor(10L, "mini", "openai", "gpt-4o-mini",
                Set.of(), null, null, null, null, 0);
        RouteCandidateDescriptor strongReasoner = descriptor(20L, "reasoner", "deepseek", "deepseek-reasoner",
                Set.of("reasoning"), null, null, null, null, 0);

        Map<Long, CandidateRuntimeSnapshot> runtime = Map.of(
                10L, new CandidateRuntimeSnapshot(10L, false, 0L, 200D, 500D, 30L, 0.99D, 0.95D, 1D, false, false,
                        tokenPrice("10", "40")),
                20L, new CandidateRuntimeSnapshot(20L, false, 0L, 1200D, 3500D, 30L, 0.98D, 0.90D, 1D, false, false,
                        tokenPrice("400", "1600"))
        );

        RequestProfile simpleReq = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment l1 = new ComplexityAssessment(ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 8, 0.9D, false);
        List<MultiObjectiveRouteScorer.ScoredCandidate> l1Ranked = scorer.scoreAndRank(
                List.of(cheapMini, strongReasoner), runtime, profileResolver,
                simpleReq, l1, RouteStrategy.BALANCED.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.08D, 5);
        assertEquals(10L, l1Ranked.getFirst().candidate().serviceId());

        // L1 在 QUALITY_FIRST 策略下不对能力分做饱和截断，优先选择高能力模型而非廉价 mini
        List<MultiObjectiveRouteScorer.ScoredCandidate> l1QualityRanked = scorer.scoreAndRank(
                List.of(cheapMini, strongReasoner), runtime, profileResolver,
                simpleReq, l1, RouteStrategy.QUALITY_FIRST.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.08D, 5);
        assertEquals(20L, l1QualityRanked.getFirst().candidate().serviceId());

        // L4 推理任务即使使用 COST_FIRST，质量门槛仍保护高能力推理模型不被廉价 mini 反向击败
        ComplexityAssessment l4 = new ComplexityAssessment(ComplexityTier.L4_REASONING, TaskDomain.REASONING, 92, 0.9D, false);
        List<MultiObjectiveRouteScorer.ScoredCandidate> l4Ranked = scorer.scoreAndRank(
                List.of(cheapMini, strongReasoner), runtime, profileResolver,
                simpleReq, l4, RouteStrategy.COST_FIRST.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.08D, 5);
        assertEquals(1, l4Ranked.size());
        assertEquals(20L, l4Ranked.getFirst().candidate().serviceId());
        assertFalse(l4Ranked.getFirst().qualityGateRelaxed());
    }

    @Test
    void unpricedModelsAreNeverExcludedAndRespectMedianVsPenalizePolicies() {
        RouteCandidateDescriptor cheap = descriptor(1L, "cheap", "openai", "gpt-4o-mini",
                Set.of(), 2, 80, 80, 80, 0);
        RouteCandidateDescriptor expensive = descriptor(2L, "expensive", "openai", "gpt-4o-mini",
                Set.of(), 2, 80, 80, 80, 0);
        RouteCandidateDescriptor unpriced = descriptor(3L, "unpriced-local", "ollama", "llama3-local",
                Set.of(), 2, 80, 80, 80, 0);

        Map<Long, CandidateRuntimeSnapshot> runtime = Map.of(
                1L, CandidateRuntimeSnapshot.healthyDefault(1L, tokenPrice("10", "20")),
                2L, CandidateRuntimeSnapshot.healthyDefault(2L, tokenPrice("1000", "2000")),
                3L, CandidateRuntimeSnapshot.healthyDefault(3L, PricingSnapshot.unpriced())
        );

        RequestProfile req = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment l2 = new ComplexityAssessment(ComplexityTier.L2_MODERATE, TaskDomain.GENERAL, 35, 0.85D, false);

        List<MultiObjectiveRouteScorer.ScoredCandidate> medianResult = scorer.scoreAndRank(
                List.of(cheap, expensive, unpriced), runtime, profileResolver,
                req, l2, RouteStrategy.COST_FIRST.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.08D, 5);
        List<MultiObjectiveRouteScorer.ScoredCandidate> penalizeResult = scorer.scoreAndRank(
                List.of(cheap, expensive, unpriced), runtime, profileResolver,
                req, l2, RouteStrategy.COST_FIRST.defaultWeights(),
                UnpricedModelPolicy.PENALIZE, null, 0.08D, 5);

        assertEquals(3, medianResult.size());
        assertEquals(3, penalizeResult.size());
        double medianCostScore = medianResult.stream()
                .filter(c -> c.candidate().serviceId().equals(3L)).findFirst().orElseThrow().costScore();
        double penalizeCostScore = penalizeResult.stream()
                .filter(c -> c.candidate().serviceId().equals(3L)).findFirst().orElseThrow().costScore();
        assertTrue(medianCostScore > penalizeCostScore,
                "PENALIZE（75分位）成本分应低于 MEDIAN_FALLBACK（50分位）");
    }

    @Test
    void stickinessBonusAndDeterministicTieBreakingByServiceId() {
        RouteCandidateDescriptor m2 = descriptor(200L, "m2", "openai", "gpt-4o-mini",
                Set.of(), 2, 80, 80, 80, 0);
        RouteCandidateDescriptor m1 = descriptor(100L, "m1", "openai", "gpt-4o-mini",
                Set.of(), 2, 80, 80, 80, 0);
        Map<Long, CandidateRuntimeSnapshot> runtime = Map.of(
                100L, CandidateRuntimeSnapshot.healthyDefault(100L, PricingSnapshot.unpriced()),
                200L, CandidateRuntimeSnapshot.healthyDefault(200L, PricingSnapshot.unpriced())
        );
        RequestProfile req = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment l1 = new ComplexityAssessment(ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.9D, false);

        // 完全平分时确定性按 serviceId 升序
        List<MultiObjectiveRouteScorer.ScoredCandidate> tied = scorer.scoreAndRank(
                List.of(m2, m1), runtime, profileResolver,
                req, l1, RouteStrategy.BALANCED.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.08D, 5);
        assertEquals(100L, tied.getFirst().candidate().serviceId());

        // 命中会话粘性时 200L 获得粘性加分反超
        List<MultiObjectiveRouteScorer.ScoredCandidate> sticky = scorer.scoreAndRank(
                List.of(m2, m1), runtime, profileResolver,
                req, l1, RouteStrategy.BALANCED.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, 200L, 0.08D, 5);
        assertEquals(200L, sticky.getFirst().candidate().serviceId());
        assertTrue(sticky.getFirst().stickyHit());
    }

    private RouteCandidateDescriptor descriptor(Long id, String name, String provider, String modelName,
                                                Set<String> tags, Integer tier, Integer gen, Integer reas,
                                                Integer code, int boost) {
        return new RouteCandidateDescriptor(
                id, name, provider, modelName, null, 128_000L, 4096L, null, null,
                Map.of(ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT),
                tags, true, tier, gen, reas, code, boost);
    }

    private PricingSnapshot tokenPrice(String inFen, String outFen) {
        return new PricingSnapshot(
                1L, BillingMode.TOKEN, "CNY", PricePeriodType.BASE, null,
                new BigDecimal(inFen), new BigDecimal(inFen), new BigDecimal(outFen), null,
                Instant.parse("2026-01-01T00:00:00Z"), null);
    }
}
