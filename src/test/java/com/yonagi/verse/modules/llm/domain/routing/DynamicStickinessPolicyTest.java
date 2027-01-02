package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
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

class DynamicStickinessPolicyTest {

    private final DynamicStickinessPolicy policy = new DynamicStickinessPolicy();

    @Test
    void bonusIsContinuousAt1024ThresholdMonotonicAndStrictlyCappedByStrategy() {
        PricingSnapshot discounted = tokenPrice("100", "20", "300");

        // 1. 短对话 (< 1024) 仅获基础偏置 0.02 且预期缓存 Token 为 0
        DynamicStickinessPolicy.StickinessValuation belowMin = policy.evaluateBonusAndCache(
                profileWithPrefix(1_500L, 1_023L, false), discounted, RouteStrategy.COST_FIRST, false, null);
        assertFalse(belowMin.cacheEligible());
        assertEquals(0L, belowMin.expectedCachedTokens());
        assertEquals(0.02D, belowMin.dynamicBonus());

        // 2. 精确在 1024 门槛处 g_len = 0 -> bonus 精确连续衔接 0.02（零悬崖）
        DynamicStickinessPolicy.StickinessValuation atMin = policy.evaluateBonusAndCache(
                profileWithPrefix(1_200L, 1_024L, false), discounted, RouteStrategy.COST_FIRST, false, null);
        assertTrue(atMin.cacheEligible());
        assertEquals(Math.round(1_024L * 0.85D), atMin.expectedCachedTokens());
        assertEquals(0.02D, atMin.dynamicBonus(), 1.0E-4D);

        // 3. 2K -> 4K -> 8K -> 16K 平滑单调增长，16K+ 饱和逼近策略上限
        double b2k = policy.evaluateBonusAndCache(
                profileWithPrefix(2_200L, 2_048L, false), discounted, RouteStrategy.COST_FIRST, false, null).dynamicBonus();
        double b4k = policy.evaluateBonusAndCache(
                profileWithPrefix(4_200L, 4_096L, false), discounted, RouteStrategy.COST_FIRST, false, null).dynamicBonus();
        double b8k = policy.evaluateBonusAndCache(
                profileWithPrefix(8_200L, 8_192L, false), discounted, RouteStrategy.COST_FIRST, false, null).dynamicBonus();
        double b16k = policy.evaluateBonusAndCache(
                profileWithPrefix(16_500L, 16_384L, false), discounted, RouteStrategy.COST_FIRST, false, null).dynamicBonus();
        assertTrue(0.02D < b2k && b2k < b4k && b4k < b8k && b8k < b16k && b16k <= 0.18D);

        // 4. 四种策略 + 自定义权重严格按上限封顶
        RequestProfile saturated = profileWithPrefix(20_000L, 20_000L, false);
        double costCap = policy.evaluateBonusAndCache(saturated, discounted, RouteStrategy.COST_FIRST, false, null).dynamicBonus();
        double balCap = policy.evaluateBonusAndCache(saturated, discounted, RouteStrategy.BALANCED, false, null).dynamicBonus();
        double customCap = policy.evaluateBonusAndCache(saturated, discounted, RouteStrategy.COST_FIRST, true, null).dynamicBonus();
        double latCap = policy.evaluateBonusAndCache(saturated, discounted, RouteStrategy.LATENCY_FIRST, false, null).dynamicBonus();
        double qualCap = policy.evaluateBonusAndCache(saturated, discounted, RouteStrategy.QUALITY_FIRST, false, null).dynamicBonus();
        assertEquals(0.18D, costCap, 1.0E-4D);
        assertEquals(0.12D, balCap, 1.0E-4D);
        assertEquals(0.12D, customCap, 1.0E-4D);
        assertEquals(0.10D, latCap, 1.0E-4D);
        assertEquals(0.05D, qualCap, 1.0E-4D);

        // 5. 新文档注入稀释前缀占比 r_prefix -> 加分显著下降
        double diluted = policy.evaluateBonusAndCache(
                profileWithPrefix(20_000L, 2_048L, false), discounted, RouteStrategy.COST_FIRST, false, null).dynamicBonus();
        assertTrue(diluted < b2k);

        // 6. 配置异常 tSat <= tMin 防除零 NaN
        DynamicStickinessPolicy.Config badSat = new DynamicStickinessPolicy.Config(
                1024L, 512L, 0.85D, 0.02D, 0.18D, 0.12D, 0.10D, 0.05D, 0.12D, 2.0D, 2500L, 8000L, 2, 3);
        DynamicStickinessPolicy.StickinessValuation safeResult = policy.evaluateBonusAndCache(
                saturated, discounted, RouteStrategy.BALANCED, false, badSat);
        assertTrue(Double.isFinite(safeResult.dynamicBonus()));
        assertEquals(0.12D, safeResult.dynamicBonus(), 1.0E-4D);
    }

    @Test
    void modelsWithoutRealCacheDiscountReceiveOnlyBaseBiasAndZeroCachedTokens() {
        RequestProfile longAgent = profileWithPrefix(20_000L, 18_000L, false);
        List<PricingSnapshot> ineligiblePrices = List.of(
                PricingSnapshot.unpriced(),
                tokenPrice("100", "100", "300"), // 无缓存差价
                tokenPrice("100", null, "300"),  // 缺缓存命中价
                tokenPrice("100", "20", null),   // 半定价缺输出价（FINDING-08）
                tokenPrice("100", "-1", "300"),  // 非法负价
                new PricingSnapshot(1L, BillingMode.REQUEST, "CNY", PricePeriodType.BASE, null,
                        null, null, null, new BigDecimal("50"), Instant.EPOCH, null),
                new PricingSnapshot(1L, BillingMode.TOKEN, "USD", PricePeriodType.BASE, null,
                        new BigDecimal("100"), new BigDecimal("20"), new BigDecimal("300"), null, Instant.EPOCH, null)
        );
        for (PricingSnapshot p : ineligiblePrices) {
            DynamicStickinessPolicy.StickinessValuation val = policy.evaluateBonusAndCache(
                    longAgent, p, RouteStrategy.COST_FIRST, false, null);
            assertFalse(val.cacheEligible());
            assertEquals(0L, val.expectedCachedTokens());
            assertEquals(0.02D, val.dynamicBonus());
        }
    }

    @Test
    void twoModelPoolGlobalBackoffExcludesSelfIsolatesTtftSamplesAndFallsBackToSessionLayer() {
        RouteCandidateDescriptor modelA = candidate(101L, "model-a");
        RouteCandidateDescriptor modelB = candidate(102L, "model-b");
        StickyAnchorState healthyAnchor = new StickyAnchorState(101L, 2, 1L, 0, 1_000L);

        // 1. 2 模型池流式：排除自身 A 后同池健康中位 = B(1200ms)，A=3000ms (>2500 且 >= 2x1200) -> 触发 LATENCY_GLOBAL
        Map<Long, CandidateRuntimeSnapshot> streamSlowRuntime = Map.of(
                101L, new CandidateRuntimeSnapshot(101L, false, 0L, 3000D, 6000D, 10L, 1D, 1D, 1D, false, false, null, 5L, CooldownReason.NONE),
                102L, new CandidateRuntimeSnapshot(102L, false, 0L, 1200D, 2500D, 10L, 1D, 1D, 1D, false, false, null, 5L, CooldownReason.NONE)
        );
        DynamicStickinessPolicy.LatencyBackoffEvaluation globalTriggered = policy.evaluateLatencyBackoff(
                101L, healthyAnchor, List.of(modelA, modelB), streamSlowRuntime, true, null);
        assertTrue(globalTriggered.triggered());
        assertEquals(StickyMigrationReason.LATENCY_GLOBAL, globalTriggered.reason());
        assertEquals(1200D, globalTriggered.peerHealthyMedianMs());

        // 2. 流式 TTFT 样本独立隔离：A 虽有 20 次同步样本，但仅 1 次流式 TTFT 毛刺 -> 绝不误触发流式全局退避
        Map<Long, CandidateRuntimeSnapshot> singleGlitchRuntime = Map.of(
                101L, new CandidateRuntimeSnapshot(101L, false, 0L, 4500D, 1500D, 20L, 1D, 1D, 1D, false, false, null, 1L, CooldownReason.NONE),
                102L, new CandidateRuntimeSnapshot(102L, false, 0L, 800D, 1400D, 20L, 1D, 1D, 1D, false, false, null, 5L, CooldownReason.NONE)
        );
        DynamicStickinessPolicy.LatencyBackoffEvaluation noGlitchTrigger = policy.evaluateLatencyBackoff(
                101L, healthyAnchor, List.of(modelA, modelB), singleGlitchRuntime, true, null);
        assertFalse(noGlitchTrigger.triggered());

        // 3. 虽达 2.5 倍但未超流式 2500ms 绝对底线 -> 不触发
        Map<Long, CandidateRuntimeSnapshot> belowFloorRuntime = Map.of(
                101L, new CandidateRuntimeSnapshot(101L, false, 0L, 2000D, 4000D, 10L, 1D, 1D, 1D, false, false, null, 5L, CooldownReason.NONE),
                102L, new CandidateRuntimeSnapshot(102L, false, 0L, 800D, 1800D, 10L, 1D, 1D, 1D, false, false, null, 5L, CooldownReason.NONE)
        );
        assertFalse(policy.evaluateLatencyBackoff(
                101L, healthyAnchor, List.of(modelA, modelB), belowFloorRuntime, true, null).triggered());

        // 4. 同池替代模型 0 样本（冷启动），但单会话连续慢计数 == 2 -> 触发 Layer 2 LATENCY_SESSION 兜底
        Map<Long, CandidateRuntimeSnapshot> coldPeerRuntime = Map.of(
                101L, new CandidateRuntimeSnapshot(101L, false, 0L, 4000D, 9000D, 10L, 1D, 1D, 1D, false, false, null, 5L, CooldownReason.NONE),
                102L, CandidateRuntimeSnapshot.healthyDefault(102L, null)
        );
        StickyAnchorState slowSessionAnchor = new StickyAnchorState(101L, 2, 1L, 2, 1_000L);
        DynamicStickinessPolicy.LatencyBackoffEvaluation sessionTriggered = policy.evaluateLatencyBackoff(
                101L, slowSessionAnchor, List.of(modelA, modelB), coldPeerRuntime, true, null);
        assertTrue(sessionTriggered.triggered());
        assertEquals(StickyMigrationReason.LATENCY_SESSION, sessionTriggered.reason());

        // 5. 达标子集仅剩原粘性唯一候选时，即使连续慢计数达标也绝不触发破粘（无同档替代模型）
        DynamicStickinessPolicy.LatencyBackoffEvaluation singleCandidateNoBackoff = policy.evaluateLatencyBackoff(
                101L, slowSessionAnchor, List.of(modelA), coldPeerRuntime, true, null);
        assertFalse(singleCandidateNoBackoff.triggered());
        assertEquals(StickyMigrationReason.NONE, singleCandidateNoBackoff.reason());
        assertEquals(0.0D, singleCandidateNoBackoff.peerHealthyMedianMs());
    }

    @Test
    void adaptiveSlowResponseAvoidsFalsePositivesOnLongSyncOutputsAndLargeColdPrefills() {
        // 1. 流式常规 2K 新增输入 -> 2500ms 精确底线
        assertFalse(policy.isSlowResponse(true, 2_400L, 4_000L, 2_000L, 0L, null, ComplexityTier.L2_MODERATE, 500D, null));
        assertTrue(policy.isSlowResponse(true, 2_600L, 4_000L, 2_000L, 0L, null, ComplexityTier.L2_MODERATE, 500D, null));

        // 2. 流式 50K 大冷预填充 -> 自动放宽至 1000 + 0.10*50000 = 6000ms
        assertFalse(policy.isSlowResponse(true, 5_500L, 9_000L, 50_000L, 0L, null, ComplexityTier.L3_COMPLEX, 500D, null));
        assertTrue(policy.isSlowResponse(true, 6_200L, 9_000L, 50_000L, 0L, null, ComplexityTier.L3_COMPLEX, 500D, null));

        // 3. 非流式短回复（150 output + 2K input -> 8000ms 精确底线）
        assertFalse(policy.isSlowResponse(false, 0L, 7_900L, 2_000L, 0L, 150L, ComplexityTier.L1_SIMPLE, 2_000D, null));
        assertTrue(policy.isSlowResponse(false, 0L, 8_200L, 2_000L, 0L, 150L, ComplexityTier.L1_SIMPLE, 2_000D, null));

        // 4. 非流式 2000-token 长代码回复（3000 + 25*2000 + 0.15*2000 = 53300ms）-> 35s 不误判，55s 判定为慢
        assertFalse(policy.isSlowResponse(false, 0L, 35_000L, 2_000L, 0L, 2_000L, ComplexityTier.L3_COMPLEX, 3_000D, null));
        assertTrue(policy.isSlowResponse(false, 0L, 55_000L, 2_000L, 0L, 2_000L, ComplexityTier.L3_COMPLEX, 3_000D, null));

        // 5. 非流式 50K 大冷预填充（200 out -> 3000 + 5000 + 7500 = 15500ms）-> 14s 不误判，16s 判慢
        assertFalse(policy.isSlowResponse(false, 0L, 14_000L, 50_000L, 0L, 200L, ComplexityTier.L3_COMPLEX, 3_000D, null));
        assertTrue(policy.isSlowResponse(false, 0L, 16_000L, 50_000L, 0L, 200L, ComplexityTier.L3_COMPLEX, 3_000D, null));

        // 6. 缺失 actualOutputTokens 时回退 ComplexityTier.estimatedOutputTokens()（L1=250 -> 3000+6250+300=9550ms）
        assertFalse(policy.isSlowResponse(false, 0L, 9_000L, 2_000L, 0L, null, ComplexityTier.L1_SIMPLE, 2_000D, null));
        assertTrue(policy.isSlowResponse(false, 0L, 10_000L, 2_000L, 0L, null, ComplexityTier.L1_SIMPLE, 2_000D, null));
    }

    private RequestProfile profileWithPrefix(long totalInputTokens, long reusablePrefixTokens, boolean stream) {
        return new RequestProfile(
                ModelOperation.CHAT_COMPLETIONS, stream, Set.of("model", "messages"), Set.of("role", "content"),
                Set.of("user"), RequestProfile.ToolChoiceKind.ABSENT,
                false, false, false, false, false, false, false, Set.of(),
                totalInputTokens, null, 1, 0, 0, 0, 0, false,
                RequestProfile.ChatProtocolFacts.EMPTY, "",
                reusablePrefixTokens, null, false, null, false);
    }

    private RouteCandidateDescriptor candidate(Long id, String name) {
        return new RouteCandidateDescriptor(
                id, name, "openai", "gpt-4o", null, 128_000L, 8192L, null, null,
                Map.of(ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT),
                Set.of(), true, 3, 85, 85, 85, 0);
    }

    private PricingSnapshot tokenPrice(String missFen, String hitFen, String outFen) {
        return new PricingSnapshot(
                1L, BillingMode.TOKEN, "CNY", PricePeriodType.BASE, null,
                missFen == null ? null : new BigDecimal(missFen),
                hitFen == null ? null : new BigDecimal(hitFen),
                outFen == null ? null : new BigDecimal(outFen),
                null, Instant.parse("2026-01-01T00:00:00Z"), null);
    }
}
