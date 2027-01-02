package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Prompt Cache 感知的动态会话粘性与双层高延迟退避纯领域策略。
 *
 * <p>零基础设施依赖（严守 {@code ArchitectureRulesTest} 边界）：通过不可变 {@link Config} 值对象接收平台阈值，
 * 统一承载三类核心决策：</p>
 * <ol>
 *     <li>可复用前缀 Token 与模型真实缓存价差感知的预期缓存 Token 及策略封顶动态加分；</li>
 *     <li>双层高延迟退避判定（Layer 1 排除自身同池健康中位相对劣化 + Layer 2 单会话连续慢兜底）；</li>
 *     <li>响应后自适应慢判定（流式考虑大冷预填充，非流式考虑实际输出长度与大冷预填充，避免长回复误破粘）。</li>
 * </ol>
 */
@Component
public class DynamicStickinessPolicy {

    private static final String CURRENCY_CNY = "CNY";
    private static final double MAX_ALLOWED_BONUS = 0.50D;
    private static final double BASE_BONUS_STRATEGY_RATIO = 0.40D;
    private static final BigDecimal TWO = BigDecimal.valueOf(2L);
    private static final double PEER_MEDIAN_ALLOWANCE_RATIO = 1.5D;
    private static final double STREAM_PREFILL_BASE_MS = 1_000.0D;
    private static final double STREAM_UNCACHED_MS_PER_TOKEN = 0.10D;
    private static final double SYNC_GEN_BASE_MS = 3_000.0D;
    private static final double SYNC_OUTPUT_MS_PER_TOKEN = 25.0D;
    private static final double SYNC_UNCACHED_MS_PER_TOKEN = 0.15D;

    /**
     * 计算粘性模型的缓存红利资格、预期缓存命中 Token 数与按生效策略封顶的动态粘性加分。
     *
     * @param profile            请求特征快照（含 {@code reusablePrefixTokens}）
     * @param pricing            粘性模型实时分时定价快照
     * @param effectiveStrategy  本次请求生效策略
     * @param usingCustomWeights 本次是否生效租户自定义四维权重（未显式策略覆盖且配置了自定义权重）
     * @param config             动态粘性参数快照（空时使用 {@link Config#DEFAULTS}）
     * @return 粘性价值评估结果
     */
    public StickinessValuation evaluateBonusAndCache(RequestProfile profile,
                                                     PricingSnapshot pricing,
                                                     RouteStrategy effectiveStrategy,
                                                     boolean usingCustomWeights,
                                                     Config config) {
        Config cfg = config == null ? Config.DEFAULTS : config;
        double bMax = resolveStrategyMaxBonus(effectiveStrategy, usingCustomWeights, cfg);
        double safeBase = clamp(cfg.baseBonus(), 0.0D, MAX_ALLOWED_BONUS);
        double bBase = Math.min(safeBase, BASE_BONUS_STRATEGY_RATIO * bMax);

        if (profile == null) {
            return new StickinessValuation(false, 0L, round4(bBase), round4(bMax));
        }
        long tIn = Math.max(1L, profile.estimatedInputTokens());
        long tPrefix = Math.max(0L, Math.min(profile.reusablePrefixTokens(), tIn));
        long tMin = Math.max(1L, cfg.minCachePrefixTokens());

        if (tPrefix < tMin || !hasRealCacheDiscount(pricing)) {
            return new StickinessValuation(false, 0L, round4(bBase), round4(bMax));
        }

        double eta = clamp01(cfg.prefixCacheEfficiency());
        long expectedCachedTokens = Math.min(tIn, Math.round(tPrefix * eta));
        double rPrefix = clamp01((double) tPrefix / (double) tIn);

        long tSat = cfg.saturationPrefixTokens();
        double gLen;
        if (tSat <= tMin) {
            // 配置异常 tSat <= tMin 时兜底为 1.0，防除零产生 NaN。
            gLen = 1.0D;
        } else {
            gLen = clamp01(Math.log((double) tPrefix / (double) tMin)
                    / Math.log((double) tSat / (double) tMin));
        }

        BigDecimal missPrice = pricing.cacheMissInputPriceFen();
        BigDecimal hitPrice = pricing.cacheHitInputPriceFen();
        // g_disc = clamp((miss - hit) / (0.50 * miss)) = clamp(2 * (miss - hit) / miss)
        double rawDisc = missPrice.subtract(hitPrice)
                .multiply(TWO)
                .divide(missPrice, 8, RoundingMode.HALF_UP)
                .doubleValue();
        double gDisc = clamp01(rawDisc);

        double bonus = bBase + (bMax - bBase) * gLen * rPrefix * gDisc;
        double boundedBonus = clamp(bonus, 0.0D, MAX_ALLOWED_BONUS);
        return new StickinessValuation(true, expectedCachedTokens, round4(boundedBonus), round4(bMax));
    }

    /**
     * 评估原粘性模型是否触发双层高延迟退避（Layer 1 全局相对劣化 + Layer 2 单会话连续慢兜底）。
     *
     * @param stickyServiceId     原粘性锚定模型服务 ID
     * @param anchor              当前会话锚点状态（含单会话连续慢计数）
     * @param qualifiedCandidates 通过硬约束与运行态过滤的合规健康候选列表
     * @param runtimeByServiceId  各候选实时运行态快照
     * @param stream              是否为流式请求
     * @param config              动态粘性参数快照
     * @return 高延迟退避评估结果（携带排除自身后的同池健康中位延迟）
     */
    public LatencyBackoffEvaluation evaluateLatencyBackoff(Long stickyServiceId,
                                                           StickyAnchorState anchor,
                                                           List<RouteCandidateDescriptor> qualifiedCandidates,
                                                           Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                                           boolean stream,
                                                           Config config) {
        Config cfg = config == null ? Config.DEFAULTS : config;
        int minSamples = Math.max(1, cfg.minLatencySamples());
        double peerMedianMs = computePoolHealthyMedianMs(
                qualifiedCandidates, runtimeByServiceId, stickyServiceId, stream, minSamples);

        if (stickyServiceId == null || qualifiedCandidates == null || qualifiedCandidates.isEmpty()) {
            return new LatencyBackoffEvaluation(false, StickyMigrationReason.NONE, peerMedianMs);
        }

        boolean stickyInQualified = false;
        for (RouteCandidateDescriptor candidate : qualifiedCandidates) {
            if (stickyServiceId.equals(candidate.serviceId())) {
                stickyInQualified = true;
                break;
            }
        }
        if (!stickyInQualified || qualifiedCandidates.size() < 2) {
            // 仅当同档达标子集存在可替代健康候选（规模 >= 2）时才允许触发高延迟破粘，避免单候选场景虚报迁移与剥夺缓存红利。
            return new LatencyBackoffEvaluation(false, StickyMigrationReason.NONE, peerMedianMs);
        }

        // Layer 1（主力防线）：全局相对劣化（排除自身后的同池健康中位 >= globalSlowRatio 倍且超绝对底线）
        CandidateRuntimeSnapshot stickyRuntime = runtimeByServiceId == null
                ? null : runtimeByServiceId.get(stickyServiceId);
        double stickyLatencyMs = extractQualifiedLatencyMs(stickyRuntime, stream, minSamples);
        double floorMs = stream ? Math.max(1L, cfg.streamSlowFloorMs()) : Math.max(1L, cfg.syncSlowFloorMs());
        double slowRatio = Double.isFinite(cfg.globalSlowRatio()) && cfg.globalSlowRatio() > 1.0D
                ? cfg.globalSlowRatio() : 2.0D;
        if (stickyLatencyMs > floorMs && peerMedianMs > 0.0D && stickyLatencyMs >= slowRatio * peerMedianMs) {
            return new LatencyBackoffEvaluation(true, StickyMigrationReason.LATENCY_GLOBAL, peerMedianMs);
        }

        // Layer 2（单会话连续慢兜底）：连续慢响应次数达到阈值
        int slowThreshold = Math.max(1, cfg.sessionConsecutiveSlowThreshold());
        if (anchor != null && anchor.hasActiveAnchor()
                && stickyServiceId.equals(anchor.serviceId())
                && anchor.consecutiveSlowCount() >= slowThreshold) {
            return new LatencyBackoffEvaluation(true, StickyMigrationReason.LATENCY_SESSION, peerMedianMs);
        }

        return new LatencyBackoffEvaluation(false, StickyMigrationReason.NONE, peerMedianMs);
    }

    /**
     * 计算同池健康且达到最小样本数候选的中位延迟（毫秒；无达标样本时返回 {@code 0.0D}）。
     *
     * @param qualifiedCandidates 合规健康候选列表
     * @param runtimeByServiceId  各候选运行态快照
     * @param excludeServiceId    需排除的候选服务 ID（如粘性模型自身，可空）
     * @param stream              流式取 {@code ewmaTtftMs/ttftSampleCount}，非流式取 {@code ewmaE2eMs/sampleCount}
     * @param minLatencySamples   生效最小样本数
     * @return 中位延迟毫秒值（无样本返回 0）
     */
    public double computePoolHealthyMedianMs(List<RouteCandidateDescriptor> qualifiedCandidates,
                                             Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                             Long excludeServiceId,
                                             boolean stream,
                                             int minLatencySamples) {
        if (qualifiedCandidates == null || qualifiedCandidates.isEmpty() || runtimeByServiceId == null) {
            return 0.0D;
        }
        int threshold = Math.max(1, minLatencySamples);
        List<Double> peerLatencies = new ArrayList<>(qualifiedCandidates.size());
        for (RouteCandidateDescriptor candidate : qualifiedCandidates) {
            Long sid = candidate.serviceId();
            if (sid == null || (excludeServiceId != null && excludeServiceId.equals(sid))) {
                continue;
            }
            double latency = extractQualifiedLatencyMs(runtimeByServiceId.get(sid), stream, threshold);
            if (latency > 0.0D) {
                peerLatencies.add(latency);
            }
        }
        if (peerLatencies.isEmpty()) {
            return 0.0D;
        }
        peerLatencies.sort(Double::compareTo);
        int size = peerLatencies.size();
        int mid = size / 2;
        if ((size & 1) == 1) {
            return peerLatencies.get(mid);
        }
        return (peerLatencies.get(mid - 1) + peerLatencies.get(mid)) / 2.0D;
    }

    /**
     * 响应后自适应慢判定（同时兼容常规短回复、长文/长代码输出及大冷预填充，避免健康长任务误破粘）。
     *
     * @param stream               是否流式请求
     * @param ttftMs               本次流式首字延迟（毫秒，非流式传 0）
     * @param e2eMs                本次端到端耗时（毫秒）
     * @param estimatedInputTokens 请求估算总输入 Token 数
     * @param expectedCachedTokens 本次预期命中缓存 Token 数（无缓存预期传 0）
     * @param actualOutputTokens   终态归一化实际输出 Token 数（可空，空时回退 {@code tier.estimatedOutputTokens()}）
     * @param tier                 本次复杂度档位（可空，空时回退 L2 默认输出估算）
     * @param peerHealthyMedianMs  路由规划期采集的同池健康中位延迟（毫秒，无样本传 0）
     * @param config               动态粘性参数快照
     * @return {@code true} 表示本次响应应累计 1 次单会话慢计数
     */
    public boolean isSlowResponse(boolean stream,
                                  long ttftMs,
                                  long e2eMs,
                                  long estimatedInputTokens,
                                  long expectedCachedTokens,
                                  Long actualOutputTokens,
                                  ComplexityTier tier,
                                  double peerHealthyMedianMs,
                                  Config config) {
        Config cfg = config == null ? Config.DEFAULTS : config;
        long uncachedInputTokens = Math.max(0L, Math.max(0L, estimatedInputTokens) - Math.max(0L, expectedCachedTokens));
        double peerAllowanceMs = (Double.isFinite(peerHealthyMedianMs) && peerHealthyMedianMs > 0.0D)
                ? PEER_MEDIAN_ALLOWANCE_RATIO * peerHealthyMedianMs
                : 0.0D;

        if (stream) {
            if (ttftMs <= 0L) {
                return false;
            }
            double floorMs = Math.max(1L, cfg.streamSlowFloorMs());
            double prefillAllowanceMs = STREAM_PREFILL_BASE_MS + STREAM_UNCACHED_MS_PER_TOKEN * uncachedInputTokens;
            double thresholdMs = Math.max(floorMs, Math.max(prefillAllowanceMs, peerAllowanceMs));
            return ttftMs > thresholdMs;
        }

        if (e2eMs <= 0L) {
            return false;
        }
        long outputTokens = (actualOutputTokens != null && actualOutputTokens > 0L)
                ? actualOutputTokens
                : (tier == null ? ComplexityTier.L2_MODERATE.estimatedOutputTokens() : tier.estimatedOutputTokens());
        double floorMs = Math.max(1L, cfg.syncSlowFloorMs());
        double genAllowanceMs = SYNC_GEN_BASE_MS
                + SYNC_OUTPUT_MS_PER_TOKEN * outputTokens
                + SYNC_UNCACHED_MS_PER_TOKEN * uncachedInputTokens;
        double thresholdMs = Math.max(floorMs, Math.max(genAllowanceMs, peerAllowanceMs));
        return e2eMs > thresholdMs;
    }

    private boolean hasRealCacheDiscount(PricingSnapshot pricing) {
        if (pricing == null || !pricing.priced() || pricing.billingMode() != BillingMode.TOKEN) {
            return false;
        }
        if (pricing.currency() != null && !CURRENCY_CNY.equalsIgnoreCase(pricing.currency())) {
            return false;
        }
        BigDecimal missPrice = pricing.cacheMissInputPriceFen();
        BigDecimal hitPrice = pricing.cacheHitInputPriceFen();
        BigDecimal outPrice = pricing.outputPriceFen();
        if (missPrice == null || hitPrice == null || outPrice == null) {
            return false;
        }
        return missPrice.compareTo(BigDecimal.ZERO) > 0
                && outPrice.compareTo(BigDecimal.ZERO) >= 0
                && hitPrice.compareTo(BigDecimal.ZERO) >= 0
                && hitPrice.compareTo(missPrice) < 0;
    }

    private double resolveStrategyMaxBonus(RouteStrategy effectiveStrategy,
                                           boolean usingCustomWeights,
                                           Config cfg) {
        double raw;
        if (usingCustomWeights) {
            raw = cfg.maxBonusCustomWeights();
        } else if (effectiveStrategy == null) {
            raw = cfg.maxBonusBalanced();
        } else {
            raw = switch (effectiveStrategy) {
                case COST_FIRST -> cfg.maxBonusCostFirst();
                case BALANCED -> cfg.maxBonusBalanced();
                case LATENCY_FIRST -> cfg.maxBonusLatencyFirst();
                case QUALITY_FIRST -> cfg.maxBonusQualityFirst();
            };
        }
        return clamp(raw, 0.0D, MAX_ALLOWED_BONUS);
    }

    private double extractQualifiedLatencyMs(CandidateRuntimeSnapshot runtime, boolean stream, int minSamples) {
        if (runtime == null) {
            return 0.0D;
        }
        if (stream) {
            if (runtime.ttftSampleCount() < minSamples) {
                return 0.0D;
            }
            return finitePositive(runtime.ewmaTtftMs());
        }
        if (runtime.sampleCount() < minSamples) {
            return 0.0D;
        }
        return finitePositive(runtime.ewmaE2eMs());
    }

    private static double finitePositive(double value) {
        return Double.isFinite(value) && value > 0.0D ? value : 0.0D;
    }

    private static double clamp01(double value) {
        return clamp(value, 0.0D, 1.0D);
    }

    private static double clamp(double value, double min, double max) {
        if (!Double.isFinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    private static double round4(double value) {
        if (!Double.isFinite(value)) {
            return 0.0D;
        }
        return Math.round(value * 10_000.0D) / 10_000.0D;
    }

    /** 动态粘性策略纯领域配置值对象（与 Spring Properties 解耦）。 */
    public record Config(
            /** 触发缓存红利评估的最小可复用前缀 Token 数。 */
            long minCachePrefixTokens,
            /** 缓存长度增长因子达到饱和（1.0）的可复用前缀 Token 数。 */
            long saturationPrefixTokens,
            /** 可复用前缀预期实际命中 KV Cache 的保守效率系数（0~1）。 */
            double prefixCacheEfficiency,
            /** 短对话或无缓存价差模型的极低基础连贯性偏置。 */
            double baseBonus,
            /** COST_FIRST 策略下的动态粘性加分上限。 */
            double maxBonusCostFirst,
            /** BALANCED 策略下的动态粘性加分上限。 */
            double maxBonusBalanced,
            /** LATENCY_FIRST 策略下的动态粘性加分上限。 */
            double maxBonusLatencyFirst,
            /** QUALITY_FIRST 策略下的动态粘性加分上限。 */
            double maxBonusQualityFirst,
            /** 租户自定义四维权重生效时的动态粘性加分上限。 */
            double maxBonusCustomWeights,
            /** 全局高延迟退避相对同池中位数的倍率门槛。 */
            double globalSlowRatio,
            /** 流式首字慢判定绝对底线（毫秒）。 */
            long streamSlowFloorMs,
            /** 非流式端到端慢判定绝对底线（毫秒）。 */
            long syncSlowFloorMs,
            /** 单会话连续慢响应触发破粘的次数门槛。 */
            int sessionConsecutiveSlowThreshold,
            /** 延迟样本生效最小调用次数。 */
            int minLatencySamples
    ) {
        /** 经评审标定的平台默认最优参数快照。 */
        public static final Config DEFAULTS = new Config(
                1_024L,
                16_384L,
                0.85D,
                0.02D,
                0.18D,
                0.12D,
                0.10D,
                0.05D,
                0.12D,
                2.0D,
                2_500L,
                8_000L,
                2,
                3
        );
    }

    /** 粘性缓存价值与加分评估结果。 */
    public record StickinessValuation(
            /** 是否满足缓存前缀门槛且模型存在真实缓存命中价差。 */
            boolean cacheEligible,
            /** 参与动态成本估算的预期缓存命中 Token 数（不满足资格时为 0）。 */
            long expectedCachedTokens,
            /** 按策略封顶平滑计算后的动态粘性加分。 */
            double dynamicBonus,
            /** 本次策略对应的动态加分封顶上限。 */
            double strategyMaxBonus
    ) {
    }

    /** 双层高延迟退避评估结果。 */
    public record LatencyBackoffEvaluation(
            /** 是否触发高延迟主动破粘退避。 */
            boolean triggered,
            /** 触发原因（{@code LATENCY_GLOBAL} / {@code LATENCY_SESSION} / {@code NONE}）。 */
            StickyMigrationReason reason,
            /** 同池其他健康达标候选的中位延迟（毫秒；无样本时为 0）。 */
            double peerHealthyMedianMs
    ) {
    }
}
