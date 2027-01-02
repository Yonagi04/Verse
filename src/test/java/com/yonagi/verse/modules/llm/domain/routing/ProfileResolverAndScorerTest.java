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

    @Test
    void scorerReportsQualityGateRejectionsPreventsColdStartBiasSpreadCliffsStickySelfDowngradeAndNaN() {
        RequestProfile multiTurnReq = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto\",\"messages\":["
                        + "{\"role\":\"user\",\"content\":\"q1\"},"
                        + "{\"role\":\"assistant\",\"content\":\"a1\"},"
                        + "{\"role\":\"user\",\"content\":\"q2\"}"
                        + "]}",
                ModelOperation.CHAT_COMPLETIONS);

        // 1. L4 质量门槛淘汰的弱模型必须在 gateRejected 中明确输出 BELOW_QUALITY_GATE
        RouteCandidateDescriptor weakMini = descriptor(10L, "mini", "openai", "gpt-4o-mini",
                Set.of(), null, null, null, null, 0);
        RouteCandidateDescriptor strongR1 = descriptor(20L, "r1", "deepseek", "deepseek-reasoner",
                Set.of("reasoning"), null, null, null, null, 0);
        ComplexityAssessment l4 = new ComplexityAssessment(ComplexityTier.L4_REASONING, TaskDomain.REASONING, 92, 0.9D, false);
        MultiObjectiveRouteScorer.ScoringOutcome l4Outcome = scorer.scoreAndRankWithDetails(
                List.of(weakMini, strongR1), Map.of(), profileResolver,
                multiTurnReq, l4, RouteStrategy.COST_FIRST.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.08D, 5);
        assertEquals(1, l4Outcome.ranked().size());
        assertTrue(l4Outcome.gateRejected().stream()
                .anyMatch(r -> r.serviceId().equals(10L)
                        && MultiObjectiveRouteScorer.REASON_BELOW_QUALITY_GATE.equals(r.reason())));

        // 2. 冷启动公平性：仅 1 个 5000ms 慢模型已预热时绝不能拿到 1.0 满分反压冷启动快模型(speed=95)
        RouteCandidateDescriptor warmedSlow = descriptor(1L, "slow", "custom", "model-a",
                Set.of(), 2, 80, 80, 80, 0);
        RouteCandidateDescriptor coldFast = descriptor(2L, "fast", "openai", "gpt-4o-mini",
                Set.of(), 2, 80, 80, 80, 0);
        Map<Long, CandidateRuntimeSnapshot> coldRuntime = Map.of(
                1L, new CandidateRuntimeSnapshot(1L, false, 0L, 0D, 5000D, 10L, 1D, 1D, 1D, false, false, PricingSnapshot.unpriced()),
                2L, CandidateRuntimeSnapshot.healthyDefault(2L, PricingSnapshot.unpriced())
        );
        ComplexityAssessment l1 = new ComplexityAssessment(ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.9D, false);
        List<MultiObjectiveRouteScorer.ScoredCandidate> coldRanked = scorer.scoreAndRank(
                List.of(warmedSlow, coldFast), coldRuntime, profileResolver,
                multiTurnReq, l1, RouteStrategy.LATENCY_FIRST.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.08D, 3);
        assertEquals(2L, coldRanked.getFirst().candidate().serviceId());
        double slowLatencyScore = coldRanked.stream()
                .filter(c -> c.candidate().serviceId().equals(1L)).findFirst().orElseThrow().latencyScore();
        assertTrue(slowLatencyScore < 0.6D, "5000ms 独自预热慢模型不应拿满分: " + slowLatencyScore);

        // 3. 最小跨度锚定：400ms vs 405ms 与微小价差不产生 1.0 vs 0.0 悬崖
        Map<Long, CandidateRuntimeSnapshot> closeRuntime = Map.of(
                1L, new CandidateRuntimeSnapshot(1L, false, 0L, 0D, 400D, 10L, 1D, 1D, 1D, false, false, tokenPrice("10", "20")),
                2L, new CandidateRuntimeSnapshot(2L, false, 0L, 0D, 405D, 10L, 1D, 1D, 1D, false, false, tokenPrice("10.01", "20.01"))
        );
        List<MultiObjectiveRouteScorer.ScoredCandidate> closeRanked = scorer.scoreAndRank(
                List.of(warmedSlow, coldFast), closeRuntime, profileResolver,
                multiTurnReq, l1, RouteStrategy.BALANCED.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.08D, 3);
        double secondLatency = closeRanked.stream()
                .filter(c -> c.candidate().serviceId().equals(2L)).findFirst().orElseThrow().latencyScore();
        double secondCost = closeRanked.stream()
                .filter(c -> c.candidate().serviceId().equals(2L)).findFirst().orElseThrow().costScore();
        assertTrue(secondLatency > 0.95D && secondCost > 0.95D);

        // 4. 粘性 50% 折扣不得污染启发式能力画像（自定义高价模型第 2 轮命中粘性不自我降档）
        RouteCandidateDescriptor customLow = descriptor(31L, "custom-low", "custom", "acme-basic",
                Set.of(), null, null, null, null, 0);
        RouteCandidateDescriptor customHigh = descriptor(32L, "custom-high", "custom", "acme-flagship",
                Set.of(), null, null, null, null, 0);
        Map<Long, CandidateRuntimeSnapshot> customRuntime = Map.of(
                31L, CandidateRuntimeSnapshot.healthyDefault(31L, tokenPrice("10", "20")),
                32L, CandidateRuntimeSnapshot.healthyDefault(32L, tokenPrice("100", "200"))
        );
        ModelCapabilityProfile withoutSticky = scorer.scoreAndRank(
                List.of(customLow, customHigh), customRuntime, profileResolver,
                multiTurnReq, l1, RouteStrategy.BALANCED.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.12D, 3)
                .stream().filter(c -> c.candidate().serviceId().equals(32L)).findFirst().orElseThrow().profile();
        ModelCapabilityProfile withSticky = scorer.scoreAndRank(
                List.of(customLow, customHigh), customRuntime, profileResolver,
                multiTurnReq, l1, RouteStrategy.BALANCED.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, 32L, 0.12D, 3)
                .stream().filter(c -> c.candidate().serviceId().equals(32L)).findFirst().orElseThrow().profile();
        assertEquals(withoutSticky.capabilityTier(), withSticky.capabilityTier());
        assertEquals(withoutSticky.generalScore(), withSticky.generalScore());

        // 5. NaN / Infinity 与超界 stickinessBonus 防护
        Map<Long, CandidateRuntimeSnapshot> nanRuntime = Map.of(
                1L, new CandidateRuntimeSnapshot(1L, false, 0L, Double.NaN, Double.POSITIVE_INFINITY,
                        10L, Double.NaN, 1D, 1D, false, false, PricingSnapshot.unpriced())
        );
        List<MultiObjectiveRouteScorer.ScoredCandidate> safeRanked = scorer.scoreAndRank(
                List.of(warmedSlow), nanRuntime, profileResolver,
                multiTurnReq, l1, RouteStrategy.BALANCED.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, 1L, 9.99D, 3);
        assertTrue(Double.isFinite(safeRanked.getFirst().totalScore()));
        assertTrue(safeRanked.getFirst().stickinessBonus() <= 0.50D);
    }

    @Test
    void profileResolverAndCatalogAvoidFalseTierClassification() {
        // MiniMax-Text-01 不应因含 mini 子串被误降为 Tier 1（无论目录还是启发式均应 >= Tier 3）
        assertTrue(profileResolver.resolve(descriptor(1L, "mm", "minimax", "MiniMax-Text-01",
                Set.of(), null, null, null, null, 0), null).capabilityTier() >= 3);
        assertTrue(profileResolver.resolve(descriptor(2L, "mm-custom", "custom", "MiniMax-Text-01",
                Set.of(), null, null, null, null, 0), null).capabilityTier() >= 3);

        // ver1-lite / tier1-fast 不应因含 r1 子串被误升为 Tier 4
        assertEquals(1, profileResolver.resolve(descriptor(3L, "v1", "custom", "ver1-lite",
                Set.of(), null, null, null, null, 0), null).capabilityTier());
        assertEquals(1, profileResolver.resolve(descriptor(4L, "t1", "custom", "tier1-fast-mini",
                Set.of(), null, null, null, null, 0), null).capabilityTier());

        // gpt-5.1-mini 启发式也不应误标为 Tier 4
        assertEquals(1, profileResolver.resolve(descriptor(5L, "g5m", "custom", "gpt-5.1-mini",
                Set.of(), null, null, null, null, 0), null).capabilityTier());

        // deepseek-r1 小参数蒸馏版应归入 Tier 1 而非满血 Tier 4
        assertEquals(1, profileResolver.resolve(descriptor(6L, "r1-1.5b", "ollama", "deepseek-r1:1.5b",
                Set.of(), null, null, null, null, 0), null).capabilityTier());
        assertEquals(1, profileResolver.resolve(descriptor(7L, "r1-7b", "deepseek", "deepseek-r1-distill-qwen-7b",
                Set.of(), null, null, null, null, 0), null).capabilityTier());

        // qwen3-coder-480b / qwen2.5-110b 超大模型应归入 Tier 3 而非 Tier 1
        assertEquals(3, profileResolver.resolve(descriptor(8L, "q480", "qwen", "qwen3-coder-480b",
                Set.of(), null, null, null, null, 0), null).capabilityTier());
        assertEquals(3, profileResolver.resolve(descriptor(9L, "q110", "qwen", "qwen2.5-110b",
                Set.of(), null, null, null, null, 0), null).capabilityTier());
    }

    @Test
    void scorerEnforcesMinQualityTierFloorEvenOnL1SimpleRequests() {
        RequestProfile simpleReq = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto:coding\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment l1 = new ComplexityAssessment(ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.95D, false);

        RouteCandidateDescriptor t1Mini = descriptor(10L, "mini", "openai", "gpt-4o-mini",
                Set.of(), 1, 70, 70, 70, 0);
        RouteCandidateDescriptor t3Flagship = descriptor(20L, "flagship", "anthropic", "claude-sonnet-4",
                Set.of(), 3, 92, 92, 95, 0);

        // 无保底时 COST_FIRST 在 L1 简单题上会保留 T1 便宜模型
        MultiObjectiveRouteScorer.ScoringOutcome noFloor = scorer.scoreAndRankWithDetails(
                List.of(t1Mini, t3Flagship), Map.of(), profileResolver,
                simpleReq, l1, RouteStrategy.COST_FIRST.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.08D, 5, null);
        assertEquals(2, noFloor.ranked().size());

        // 设置 minQualityTier = L3_COMPLEX 保底后，即使是 L1 简单题，T1 模型也会被质量门槛拦截，仅 T3 入围
        MultiObjectiveRouteScorer.ScoringOutcome l3Floor = scorer.scoreAndRankWithDetails(
                List.of(t1Mini, t3Flagship), Map.of(), profileResolver,
                simpleReq, l1, RouteStrategy.COST_FIRST.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.08D, 5, ComplexityTier.L3_COMPLEX);
        assertEquals(1, l3Floor.ranked().size());
        assertEquals(20L, l3Floor.ranked().getFirst().candidate().serviceId());
        assertTrue(l3Floor.gateRejected().stream()
                .anyMatch(r -> r.serviceId().equals(10L)
                        && MultiObjectiveRouteScorer.REASON_BELOW_QUALITY_GATE.equals(r.reason())));
    }

    @Test
    void dynamicCachedTokensRewardSingleTurnToolLoopAndDemoteMovesSlowStickyToBackWithinQualityGate() {
        // 1. 单 user 多轮工具循环（turnCount=1，但 expectedStickyCachedTokens=15000）应获得真实缓存成本折价
        RequestProfile toolLoop = new RequestProfile(
                ModelOperation.CHAT_COMPLETIONS, false, Set.of("model", "messages"), Set.of("role", "content"),
                Set.of("user", "assistant", "tool"), RequestProfile.ToolChoiceKind.ABSENT,
                false, false, false, false, false, true, false, Set.of(),
                20_000L, null, 1, 500, 2, 40, 0, false,
                RequestProfile.ChatProtocolFacts.EMPTY, "",
                18_000L, "pck-agent", false, null, false);
        ComplexityAssessment l3 = new ComplexityAssessment(ComplexityTier.L3_COMPLEX, TaskDomain.CODING, 75, 0.9D, false);

        RouteCandidateDescriptor modelA = descriptor(10L, "model-a", "anthropic", "claude-sonnet-4",
                Set.of(), 3, 88, 88, 90, 0);
        RouteCandidateDescriptor modelB = descriptor(20L, "model-b", "openai", "gpt-4o",
                Set.of(), 3, 88, 88, 90, 0);
        PricingSnapshot discountedA = new PricingSnapshot(1L, BillingMode.TOKEN, "CNY", PricePeriodType.BASE, null,
                new BigDecimal("100"), new BigDecimal("10"), new BigDecimal("200"), null, Instant.EPOCH, null);
        PricingSnapshot cheaperMissB = new PricingSnapshot(2L, BillingMode.TOKEN, "CNY", PricePeriodType.BASE, null,
                new BigDecimal("80"), new BigDecimal("80"), new BigDecimal("200"), null, Instant.EPOCH, null);
        Map<Long, CandidateRuntimeSnapshot> runtime = Map.of(
                10L, CandidateRuntimeSnapshot.healthyDefault(10L, discountedA),
                20L, CandidateRuntimeSnapshot.healthyDefault(20L, cheaperMissB)
        );

        // 动态预期缓存命中 15000 tokens 使原本未命中更贵的 modelA 综合成本反超 modelB
        MultiObjectiveRouteScorer.ScoringOutcome dynamicSticky = scorer.scoreAndRankWithDetails(
                List.of(modelA, modelB), runtime, profileResolver,
                toolLoop, l3, RouteStrategy.COST_FIRST.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, 10L, 0.16D, 3, null, 15_300L, null);
        assertEquals(10L, dynamicSticky.ranked().getFirst().candidate().serviceId());
        assertTrue(dynamicSticky.ranked().getFirst().estimatedCostFen() < dynamicSticky.ranked().get(1).estimatedCostFen());

        // 2. 高延迟退避 demoteServiceId=20L：即使 20L 在 COST_FIRST 下得分最高，在达标子集 >= 2 时必须顺位后置为末位兜底
        MultiObjectiveRouteScorer.ScoringOutcome demoted = scorer.scoreAndRankWithDetails(
                List.of(modelA, modelB), runtime, profileResolver,
                toolLoop, l3, RouteStrategy.COST_FIRST.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.0D, 3, null, null, 20L);
        assertEquals(2, demoted.ranked().size());
        assertEquals(10L, demoted.ranked().getFirst().candidate().serviceId());
        assertEquals(20L, demoted.ranked().getLast().candidate().serviceId());

        // 3. 质量门槛仅剩唯一达标模型时，demoteServiceId 仍保留在首位，绝不击穿质量门槛
        RouteCandidateDescriptor weakMini = descriptor(30L, "weak-mini", "openai", "gpt-4o-mini",
                Set.of(), 1, 60, 60, 60, 0);
        MultiObjectiveRouteScorer.ScoringOutcome onlyQualified = scorer.scoreAndRankWithDetails(
                List.of(modelB, weakMini), runtime, profileResolver,
                toolLoop, l3, RouteStrategy.COST_FIRST.defaultWeights(),
                UnpricedModelPolicy.MEDIAN_FALLBACK, null, 0.0D, 3, null, null, 20L);
        assertEquals(1, onlyQualified.ranked().size());
        assertEquals(20L, onlyQualified.ranked().getFirst().candidate().serviceId());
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
