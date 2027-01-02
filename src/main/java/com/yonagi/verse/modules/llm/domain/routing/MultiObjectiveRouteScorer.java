package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 多目标路由评分引擎：两步式「质量门槛（Quality-Gated）+ 四维归一化加权评分」。
 *
 * <p>核心不变量：</p>
 * <ul>
 *     <li>L3/L4 复杂与推理任务受质量门槛保护，不会被低价弱模型反向击败，且被门槛淘汰的候选会显式返回 {@code BELOW_QUALITY_GATE}；</li>
 *     <li>未配置定价（UNPRICED）模型永不排除，按策略以中位价或 75 分位价公平参与成本打分；</li>
 *     <li>成本与延迟均带最小跨度锚定且防冷启动偏置，避免微弱噪声拉开 1.0/0.0 悬崖分差；</li>
 *     <li>画像启发式价格分位使用不含粘性折扣的基准价，防止多轮粘性导致自我降档；</li>
 *     <li>排序具备严格确定性（平分按 {@code serviceId} 升序）与全链路非有限数防护。</li>
 * </ul>
 */
@Slf4j
@Component
public class MultiObjectiveRouteScorer {

    /** 质量门槛淘汰原因码。 */
    public static final String REASON_BELOW_QUALITY_GATE = "BELOW_QUALITY_GATE";

    private static final String CURRENCY_CNY = "CNY";
    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000L);
    private static final double EPSILON = 1.0E-9D;
    private static final double QUALITY_FALLBACK_BAND = 10.0D;
    private static final double STICKY_CACHE_HIT_RATIO = 0.50D;
    private static final double MAX_STICKINESS_BONUS = 0.50D;
    /** 成本对数归一化最小跨度锚定（避免 0.1000 vs 0.1001 产生 1.0/0.0 悬崖分差）。 */
    private static final double MIN_LOG_COST_SPREAD = 0.25D;
    /** 延迟线性归一化最小跨度锚定（毫秒，避免 400ms vs 405ms 产生 1.0/0.0 悬崖分差）。 */
    private static final double MIN_LATENCY_SPREAD_MS = 500.0D;
    /** 单模型预热时的绝对延迟中位参考（流式 1.5s / 非流式 3.0s），防止慢模型独自预热拿满分反压冷启动快模型。 */
    private static final double SINGLE_OBSERVED_REF_STREAM_MS = 1_500.0D;
    private static final double SINGLE_OBSERVED_REF_SYNC_MS = 3_000.0D;

    /**
     * 对通过硬约束过滤的候选列表执行质量门槛与多目标评分排序（兼容便捷入口，仅返回排序结果）。
     */
    public List<ScoredCandidate> scoreAndRank(List<RouteCandidateDescriptor> candidates,
                                              Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                              ModelCapabilityProfileResolver profileResolver,
                                              RequestProfile requestProfile,
                                              ComplexityAssessment assessment,
                                              RouteWeights weights,
                                              UnpricedModelPolicy unpricedPolicy,
                                              Long stickyServiceId,
                                              double stickinessBonus,
                                              int minLatencySamples) {
        return scoreAndRankWithDetails(
                candidates, runtimeByServiceId, profileResolver, requestProfile,
                assessment, weights, unpricedPolicy, stickyServiceId, stickinessBonus, minLatencySamples
        ).ranked();
    }

    /**
     * 对通过硬约束过滤的候选列表执行质量门槛与多目标评分排序，同时返回被质量门槛淘汰的诊断记录。
     *
     * @param candidates           合规健康候选列表
     * @param runtimeByServiceId   候选运行态与实时分时定价快照
     * @param profileResolver      三层模型能力画像解析器
     * @param requestProfile       请求特征快照
     * @param assessment           复杂度评估结果
     * @param weights              本次生效四维整数百分比权重
     * @param unpricedPolicy       未定价模型成本处理策略
     * @param stickyServiceId      当前会话粘性命中的模型 ID（可空）
     * @param stickinessBonus      命中粘性时的加分（约束至 0.0~0.5）
     * @param minLatencySamples    实时延迟样本生效最小调用数
     * @return 含排序结果与质量门槛淘汰明细的评分输出
     */
    public ScoringOutcome scoreAndRankWithDetails(List<RouteCandidateDescriptor> candidates,
                                                  Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                                  ModelCapabilityProfileResolver profileResolver,
                                                  RequestProfile requestProfile,
                                                  ComplexityAssessment assessment,
                                                  RouteWeights weights,
                                                  UnpricedModelPolicy unpricedPolicy,
                                                  Long stickyServiceId,
                                                  double stickinessBonus,
                                                  int minLatencySamples) {
        return scoreAndRankWithDetails(candidates, runtimeByServiceId, profileResolver, requestProfile,
                assessment, weights, unpricedPolicy, stickyServiceId, stickinessBonus, minLatencySamples, null);
    }

    /**
     * 对通过硬约束过滤的候选列表执行质量门槛与多目标评分排序，同时返回被质量门槛淘汰的诊断记录。
     *
     * @param minQualityTier 可选最低能力档位保底（如 {@code L2_MODERATE} / {@code L3_COMPLEX}）；
     *                       非空时将质量门槛与能力饱和档位提升至 {@code max(assessment.tier, minQualityTier)}，
     *                       不影响对外复杂度观测与输出 Token 费用估算
     */
    public ScoringOutcome scoreAndRankWithDetails(List<RouteCandidateDescriptor> candidates,
                                                  Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                                  ModelCapabilityProfileResolver profileResolver,
                                                  RequestProfile requestProfile,
                                                  ComplexityAssessment assessment,
                                                  RouteWeights weights,
                                                  UnpricedModelPolicy unpricedPolicy,
                                                  Long stickyServiceId,
                                                  double stickinessBonus,
                                                  int minLatencySamples,
                                                  ComplexityTier minQualityTier) {
        return scoreAndRankWithDetails(candidates, runtimeByServiceId, profileResolver, requestProfile,
                assessment, weights, unpricedPolicy, stickyServiceId, stickinessBonus,
                minLatencySamples, minQualityTier, null, null);
    }

    /**
     * 对通过硬约束过滤的候选列表执行质量门槛与多目标评分排序（支持动态 Prompt Cache 预期命中 Token 与高延迟慢模型末位后置）。
     *
     * @param expectedStickyCachedTokens 动态模式下粘性模型的预期缓存命中 Token 数；
     *                                   传入 {@code null} 时沿用传统静态 50% 命中估算（供 {@code STATIC} 回退模式与旧单测兼容）
     * @param demoteServiceId            触发高延迟退避时需在质量门槛达标子集（规模 {@code >= 2}）内顺位后置为末位兜底的模型 ID（可空）
     */
    public ScoringOutcome scoreAndRankWithDetails(List<RouteCandidateDescriptor> candidates,
                                                  Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                                  ModelCapabilityProfileResolver profileResolver,
                                                  RequestProfile requestProfile,
                                                  ComplexityAssessment assessment,
                                                  RouteWeights weights,
                                                  UnpricedModelPolicy unpricedPolicy,
                                                  Long stickyServiceId,
                                                  double stickinessBonus,
                                                  int minLatencySamples,
                                                  ComplexityTier minQualityTier,
                                                  Long expectedStickyCachedTokens,
                                                  Long demoteServiceId) {
        return scoreAndRankWithDetails(
                candidates, runtimeByServiceId, profileResolver, requestProfile, assessment,
                weights, unpricedPolicy, minLatencySamples, minQualityTier,
                new StickinessScoringContext(
                        stickyServiceId, stickinessBonus, expectedStickyCachedTokens, demoteServiceId));
    }

    /**
     * 对通过硬约束过滤的候选列表执行质量门槛与多目标评分排序（使用不可变 {@link StickinessScoringContext} 收拢粘性与退避参数）。
     */
    public ScoringOutcome scoreAndRankWithDetails(List<RouteCandidateDescriptor> candidates,
                                                  Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                                  ModelCapabilityProfileResolver profileResolver,
                                                  RequestProfile requestProfile,
                                                  ComplexityAssessment assessment,
                                                  RouteWeights weights,
                                                  UnpricedModelPolicy unpricedPolicy,
                                                  int minLatencySamples,
                                                  ComplexityTier minQualityTier,
                                                  StickinessScoringContext stickiness) {
        if (candidates == null || candidates.isEmpty()) {
            return new ScoringOutcome(List.of(), List.of());
        }
        QualityGateSelection gateSelection = selectQualityGate(
                candidates, runtimeByServiceId, profileResolver, requestProfile, assessment, minQualityTier);
        return scoreGatePassed(
                gateSelection, requestProfile, assessment, weights, unpricedPolicy, minLatencySamples, stickiness);
    }

    /**
     * Step 1 质量门槛预筛（零粘性依赖）：基于不含粘性折扣的基准价计算价格分位与三层能力画像，
     * 产出同档质量门槛达标子集与 {@code BELOW_QUALITY_GATE} 淘汰明细，供动态粘性在同档子集内精准评估延迟退避。
     */
    public QualityGateSelection selectQualityGate(List<RouteCandidateDescriptor> candidates,
                                                  Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                                  ModelCapabilityProfileResolver profileResolver,
                                                  RequestProfile requestProfile,
                                                  ComplexityAssessment assessment,
                                                  ComplexityTier minQualityTier) {
        ComplexityTier effectiveQualityTier = (minQualityTier != null
                && minQualityTier.level() > assessment.tier().level())
                ? minQualityTier : assessment.tier();
        if (candidates == null || candidates.isEmpty()) {
            return new QualityGateSelection(effectiveQualityTier, List.of(), List.of(), false);
        }
        // 1. 仅基于不含粘性折扣的基准价计算画像启发式价格分位，防止多轮粘性导致自我降档。
        Map<Long, Double> baseCosts = new HashMap<>(candidates.size());
        List<Double> basePricedValues = new ArrayList<>();
        for (RouteCandidateDescriptor candidate : candidates) {
            CandidateRuntimeSnapshot runtime = runtimeFor(candidate.serviceId(), runtimeByServiceId);
            Double baseCostFen = estimateCostFen(runtime.pricingSnapshot(), requestProfile, assessment.tier(), 0L);
            if (baseCostFen != null) {
                baseCosts.put(candidate.serviceId(), baseCostFen);
                basePricedValues.add(baseCostFen);
            }
        }
        basePricedValues.sort(Double::compareTo);
        Map<Long, Double> relativePriceRanks = computePricePercentiles(baseCosts, basePricedValues);

        // 2. 解析全部候选三层能力画像并计算当前任务领域有效能力分
        List<GatePassedCandidate> evaluated = new ArrayList<>(candidates.size());
        double maxEffectiveCapability = 0.0D;
        for (RouteCandidateDescriptor candidate : candidates) {
            ModelCapabilityProfile capProfile = profileResolver.resolve(
                    candidate, relativePriceRanks.get(candidate.serviceId()));
            double effectiveCap = capProfile.effectiveCapabilityScore(
                    assessment.domain(), candidate.hasTag(RequestFeatureExtractor.TAG_REASONING));
            maxEffectiveCapability = Math.max(maxEffectiveCapability, effectiveCap);
            evaluated.add(new GatePassedCandidate(
                    candidate,
                    runtimeFor(candidate.serviceId(), runtimeByServiceId),
                    capProfile,
                    effectiveCap,
                    baseCosts.get(candidate.serviceId())));
        }

        // 3. 质量门槛过滤（支持路由组最低能力档位保底；达标子集非空时优先，否则平滑放宽至 Top 10 分带）
        double threshold = effectiveQualityTier.qualityThreshold();
        List<GatePassedCandidate> gatePassed = new ArrayList<>();
        List<HardConstraintFilter.RejectedCandidate> gateRejected = new ArrayList<>();
        for (GatePassedCandidate entry : evaluated) {
            if (entry.effectiveCapability() >= threshold) {
                gatePassed.add(entry);
            }
        }
        boolean gateRelaxed = false;
        if (gatePassed.isEmpty()) {
            gateRelaxed = true;
            double relaxedFloor = maxEffectiveCapability - QUALITY_FALLBACK_BAND;
            for (GatePassedCandidate entry : evaluated) {
                if (entry.effectiveCapability() >= relaxedFloor) {
                    gatePassed.add(entry);
                } else {
                    gateRejected.add(new HardConstraintFilter.RejectedCandidate(
                            entry.candidate().serviceId(), entry.candidate().name(),
                            REASON_BELOW_QUALITY_GATE, false));
                }
            }
        } else {
            for (GatePassedCandidate entry : evaluated) {
                if (entry.effectiveCapability() < threshold) {
                    gateRejected.add(new HardConstraintFilter.RejectedCandidate(
                            entry.candidate().serviceId(), entry.candidate().name(),
                            REASON_BELOW_QUALITY_GATE, false));
                }
            }
        }
        if (gatePassed.isEmpty()) {
            gatePassed = evaluated;
            gateRejected.clear();
        }
        return new QualityGateSelection(
                effectiveQualityTier, List.copyOf(gatePassed), List.copyOf(gateRejected), gateRelaxed);
    }

    /**
     * Step 2 多目标评分排序：在 {@link #selectQualityGate} 产出的同档达标子集内叠加粘性缓存折扣、
     * 四维归一化得分、确定性排序及高延迟慢模型末位后置。
     */
    public ScoringOutcome scoreGatePassed(QualityGateSelection gateSelection,
                                          RequestProfile requestProfile,
                                          ComplexityAssessment assessment,
                                          RouteWeights weights,
                                          UnpricedModelPolicy unpricedPolicy,
                                          int minLatencySamples,
                                          StickinessScoringContext stickiness) {
        if (gateSelection == null || gateSelection.passed().isEmpty()) {
            return new ScoringOutcome(List.of(),
                    gateSelection == null ? List.of() : gateSelection.gateRejected());
        }
        StickinessScoringContext ctx = stickiness == null ? StickinessScoringContext.NONE : stickiness;
        Long stickyServiceId = ctx.stickyServiceId();
        double stickinessBonus = ctx.stickinessBonus();
        Long expectedStickyCachedTokens = ctx.expectedStickyCachedTokens();
        Long demoteServiceId = ctx.demoteServiceId();
        ComplexityTier effectiveQualityTier = gateSelection.effectiveQualityTier();
        boolean gateRelaxed = gateSelection.gateRelaxed();

        // 4. 在达标子集内叠加粘性缓存折扣，并计算未定价兜底成本、能力区间与对数成本/实时延迟边界
        List<EvaluatedEntry> gatePassed = new ArrayList<>(gateSelection.passed().size());
        List<Double> subsetPriced = new ArrayList<>();
        double minRealLatency = Double.POSITIVE_INFINITY;
        double maxRealLatency = Double.NEGATIVE_INFINITY;
        int observedLatencyCount = 0;
        double minSubsetCap = Double.POSITIVE_INFINITY;
        double maxSubsetCap = Double.NEGATIVE_INFINITY;
        for (GatePassedCandidate item : gateSelection.passed()) {
            boolean isSticky = stickyServiceId != null && stickyServiceId.equals(item.candidate().serviceId());
            Double scoringCostFen;
            if (!isSticky) {
                scoringCostFen = item.baseCostFen();
            } else if (expectedStickyCachedTokens != null) {
                scoringCostFen = estimateCostFen(
                        item.runtime().pricingSnapshot(), requestProfile, assessment.tier(), expectedStickyCachedTokens);
            } else {
                scoringCostFen = estimateCostFen(item.runtime().pricingSnapshot(), requestProfile, assessment.tier(), true);
            }
            EvaluatedEntry entry = new EvaluatedEntry(
                    item.candidate(), item.runtime(), item.profile(), item.effectiveCapability(), scoringCostFen);
            gatePassed.add(entry);

            minSubsetCap = Math.min(minSubsetCap, entry.effectiveCapability());
            maxSubsetCap = Math.max(maxSubsetCap, entry.effectiveCapability());
            if (entry.rawCostFen() != null) {
                subsetPriced.add(entry.rawCostFen());
            }
            double obsLatency = observedLatencyMs(entry.runtime(), requestProfile.stream(), minLatencySamples);
            if (obsLatency > 0.0D) {
                observedLatencyCount++;
                minRealLatency = Math.min(minRealLatency, obsLatency);
                maxRealLatency = Math.max(maxRealLatency, obsLatency);
            }
        }
        subsetPriced.sort(Double::compareTo);
        Double unpricedFallbackCost = subsetPriced.isEmpty() ? null
                : percentile(subsetPriced, unpricedPolicy == UnpricedModelPolicy.PENALIZE ? 0.75D : 0.50D);

        double minLogCost = Double.POSITIVE_INFINITY;
        double maxLogCost = Double.NEGATIVE_INFINITY;
        Map<Long, Double> effectiveCostByService = new HashMap<>(gatePassed.size());
        for (EvaluatedEntry entry : gatePassed) {
            Double effectiveCost = entry.rawCostFen() != null ? entry.rawCostFen() : unpricedFallbackCost;
            if (effectiveCost != null && Double.isFinite(effectiveCost)) {
                effectiveCostByService.put(entry.candidate().serviceId(), effectiveCost);
                double logCost = Math.log1p(Math.max(0.0D, effectiveCost));
                minLogCost = Math.min(minLogCost, logCost);
                maxLogCost = Math.max(maxLogCost, logCost);
            }
        }

        double boundedStickiness = Double.isFinite(stickinessBonus)
                ? Math.max(0.0D, Math.min(MAX_STICKINESS_BONUS, stickinessBonus))
                : 0.0D;

        // 5. Step 2: 计算四维归一化得分并确定性排序
        List<ScoredCandidate> scored = new ArrayList<>(gatePassed.size());
        for (EvaluatedEntry entry : gatePassed) {
            Long serviceId = entry.candidate().serviceId();
            double capScore = computeCapabilityScore(
                    entry.effectiveCapability(), effectiveQualityTier, weights, minSubsetCap, maxSubsetCap);

            Double effectiveCost = effectiveCostByService.get(serviceId);
            double costScore;
            if (effectiveCost == null) {
                costScore = 0.50D;
            } else {
                double logCost = Math.log1p(Math.max(0.0D, effectiveCost));
                double costSpread = Math.max(MIN_LOG_COST_SPREAD, maxLogCost - minLogCost);
                costScore = clamp01(1.0D - (logCost - minLogCost) / costSpread);
            }

            double obsLatency = observedLatencyMs(entry.runtime(), requestProfile.stream(), minLatencySamples);
            double latencyScore;
            if (obsLatency > 0.0D) {
                if (observedLatencyCount >= 2) {
                    double latencySpread = Math.max(MIN_LATENCY_SPREAD_MS, maxRealLatency - minRealLatency);
                    latencyScore = clamp01(1.0D - (obsLatency - minRealLatency) / latencySpread);
                } else {
                    double refMs = requestProfile.stream()
                            ? SINGLE_OBSERVED_REF_STREAM_MS : SINGLE_OBSERVED_REF_SYNC_MS;
                    latencyScore = clamp01(refMs / (refMs + obsLatency));
                }
            } else {
                latencyScore = clamp01(entry.profile().speedScore() / 100.0D);
            }

            double availScore = 0.60D * clamp01(entry.runtime().recentSuccessRate())
                    + 0.25D * clamp01(entry.runtime().rateHeadroomRatio())
                    + 0.15D * clamp01(entry.runtime().recoveryRampFactor());

            double weighted = (weights.capability() * capScore
                    + weights.cost() * costScore
                    + weights.latency() * latencyScore
                    + weights.availability() * availScore) / 100.0D;
            double boost = entry.profile().priorityBoost() / 100.0D;
            boolean stickyHit = stickyServiceId != null && stickyServiceId.equals(serviceId);
            double stickyAdj = stickyHit ? boundedStickiness : 0.0D;
            double totalScore = weighted + boost + stickyAdj;

            scored.add(new ScoredCandidate(
                    entry.candidate(),
                    entry.profile(),
                    entry.effectiveCapability(),
                    entry.rawCostFen(),
                    entry.rawCostFen() == null,
                    round4(capScore),
                    round4(costScore),
                    round4(latencyScore),
                    round4(availScore),
                    round4(stickyAdj),
                    round4(totalScore),
                    stickyHit,
                    gateRelaxed
            ));
        }

        scored.sort(Comparator.comparingDouble(ScoredCandidate::totalScore).reversed()
                .thenComparingLong(item -> item.candidate().serviceId()));
        // 高延迟退避后置：仅在质量门槛达标子集存在健康替代候选（size >= 2）时将原慢模型移至末位兜底，绝不击穿质量门槛。
        if (demoteServiceId != null && scored.size() >= 2) {
            int demoteIdx = -1;
            for (int i = 0; i < scored.size(); i++) {
                if (demoteServiceId.equals(scored.get(i).candidate().serviceId())) {
                    demoteIdx = i;
                    break;
                }
            }
            if (demoteIdx >= 0 && demoteIdx < scored.size() - 1) {
                ScoredCandidate demoted = scored.remove(demoteIdx);
                scored.add(demoted);
            }
        }
        return new ScoringOutcome(List.copyOf(scored), gateSelection.gateRejected());
    }

    private double computeCapabilityScore(double effectiveCapability,
                                          ComplexityTier tier,
                                          RouteWeights weights,
                                          double minSubsetCap,
                                          double maxSubsetCap) {
        // 简单/中等任务在非质量优先策略下对能力分做饱和封顶，避免用昂贵旗舰模型处理简单问答。
        if (tier.saturateCapability() && (weights == null || weights.capability() < 60)) {
            return clamp01(effectiveCapability / (double) tier.capabilitySaturation());
        }
        // 非饱和模式采用有最小跨度锚定（20 分）的相对归一化，使能力分与成本/延迟分处于同一 [0,1] 量纲且不放大 1~2 分噪声。
        double spread = Math.max(20.0D, maxSubsetCap - minSubsetCap);
        return clamp01(1.0D - (maxSubsetCap - effectiveCapability) / spread);
    }

    /**
     * 按请求特征与复杂度档位估算单次调用费用（CNY 分；未定价或非 CNY 返回 {@code null}）。
     *
     * <p>供主路由静态回退模式与 Shadow Mode 同口径对比共同复用。</p>
     */
    public Double estimateCostFen(PricingSnapshot pricing,
                                  RequestProfile requestProfile,
                                  ComplexityTier tier,
                                  boolean stickyHit) {
        long cachedTokens = stickyHit && requestProfile != null && requestProfile.turnCount() >= 2
                ? Math.round(requestProfile.estimatedInputTokens() * STICKY_CACHE_HIT_RATIO)
                : 0L;
        return estimateCostFen(pricing, requestProfile, tier, cachedTokens);
    }

    /**
     * 按显式预期缓存命中 Token 数估算单次调用费用（CNY 分；未定价或非 CNY 返回 {@code null}）。
     */
    public Double estimateCostFen(PricingSnapshot pricing,
                                  RequestProfile requestProfile,
                                  ComplexityTier tier,
                                  long expectedCachedTokens) {
        if (pricing == null || !pricing.priced() || requestProfile == null || tier == null) {
            return null;
        }
        if (pricing.currency() != null && !CURRENCY_CNY.equalsIgnoreCase(pricing.currency())) {
            log.warn("[llm-routing] 检测到非 CNY 定价快照 currency={}，降级按未定价参与评分", pricing.currency());
            return null;
        }
        if (pricing.billingMode() == BillingMode.REQUEST) {
            if (pricing.requestPriceFen() == null) {
                return null;
            }
            double val = pricing.requestPriceFen().doubleValue();
            return Double.isFinite(val) && val >= 0.0D ? val : null;
        }
        BigDecimal missPrice = pricing.cacheMissInputPriceFen();
        BigDecimal hitPrice = pricing.cacheHitInputPriceFen() != null ? pricing.cacheHitInputPriceFen() : missPrice;
        BigDecimal outPrice = pricing.outputPriceFen();
        if (missPrice == null || outPrice == null) {
            return null;
        }
        long inputTokens = requestProfile.estimatedInputTokens();
        long outputTokens = requestProfile.requestedMaxOutputTokens() != null
                ? Math.min(requestProfile.requestedMaxOutputTokens(), tier.estimatedOutputTokens() * 2L)
                : tier.estimatedOutputTokens();
        long cachedTokens = Math.max(0L, Math.min(inputTokens, expectedCachedTokens));
        long missTokens = Math.max(0L, inputTokens - cachedTokens);

        BigDecimal total = BigDecimal.valueOf(missTokens).multiply(missPrice)
                .add(BigDecimal.valueOf(cachedTokens).multiply(hitPrice))
                .add(BigDecimal.valueOf(outputTokens).multiply(outPrice))
                .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
        double value = total.doubleValue();
        return Double.isFinite(value) ? Math.max(0.0D, value) : null;
    }

    private double observedLatencyMs(CandidateRuntimeSnapshot runtime, boolean stream, int minSamples) {
        int threshold = Math.max(1, minSamples);
        double ttft = runtime.ttftSampleCount() >= threshold ? finitePositive(runtime.ewmaTtftMs()) : 0.0D;
        double e2e = runtime.sampleCount() >= threshold ? finitePositive(runtime.ewmaE2eMs()) : 0.0D;
        if (ttft > 0.0D && e2e > 0.0D) {
            return stream ? (0.70D * ttft + 0.30D * e2e) : (0.70D * e2e + 0.30D * ttft);
        }
        return ttft > 0.0D ? ttft : e2e;
    }

    private Map<Long, Double> computePricePercentiles(Map<Long, Double> rawCosts, List<Double> sortedPrices) {
        Map<Long, Double> ranks = new HashMap<>();
        if (sortedPrices.size() <= 1) {
            return ranks;
        }
        double min = sortedPrices.getFirst();
        double max = sortedPrices.getLast();
        if (Math.abs(max - min) < EPSILON) {
            return ranks;
        }
        rawCosts.forEach((id, cost) -> ranks.put(id, clamp01((cost - min) / (max - min))));
        return ranks;
    }

    private double percentile(List<Double> sortedValues, double p) {
        if (sortedValues.size() == 1) {
            return sortedValues.getFirst();
        }
        double index = p * (sortedValues.size() - 1);
        int lower = (int) Math.floor(index);
        int upper = (int) Math.ceil(index);
        if (lower == upper) {
            return sortedValues.get(lower);
        }
        double weight = index - lower;
        return sortedValues.get(lower) * (1.0D - weight) + sortedValues.get(upper) * weight;
    }

    private CandidateRuntimeSnapshot runtimeFor(Long serviceId, Map<Long, CandidateRuntimeSnapshot> map) {
        CandidateRuntimeSnapshot snapshot = map == null ? null : map.get(serviceId);
        return snapshot != null ? snapshot : CandidateRuntimeSnapshot.healthyDefault(serviceId, null);
    }

    private static double finitePositive(double value) {
        return Double.isFinite(value) && value > 0.0D ? value : 0.0D;
    }

    private static double clamp01(double value) {
        if (!Double.isFinite(value)) {
            return 0.0D;
        }
        return Math.max(0.0D, Math.min(1.0D, value));
    }

    private static double round4(double value) {
        if (!Double.isFinite(value)) {
            return 0.0D;
        }
        return Math.round(value * 10_000.0D) / 10_000.0D;
    }

    private record EvaluatedEntry(
            RouteCandidateDescriptor candidate,
            CandidateRuntimeSnapshot runtime,
            ModelCapabilityProfile profile,
            double effectiveCapability,
            Double rawCostFen) {
    }

    /** 评分阶段的会话粘性与高延迟退避参数对象（收拢离散同类型位置参数，防止误传）。 */
    public record StickinessScoringContext(
            /** 当前会话粘性命中的模型服务 ID（可空）。 */
            Long stickyServiceId,
            /** 命中粘性时的加分（约束至 0.0~0.5）。 */
            double stickinessBonus,
            /** 动态模式下粘性模型的预期缓存命中 Token 数；为空时沿用传统静态 50% 命中估算。 */
            Long expectedStickyCachedTokens,
            /** 触发高延迟退避时需在质量门槛达标子集（规模 {@code >= 2}）内顺位后置为末位兜底的模型 ID（可空）。 */
            Long demoteServiceId
    ) {
        /** 无粘性与无退避后置的默认空上下文。 */
        public static final StickinessScoringContext NONE = new StickinessScoringContext(null, 0.0D, null, null);
    }

    /** 通过质量门槛预筛的单个同档候选及其基准成本与能力画像快照。 */
    public record GatePassedCandidate(
            /** 候选模型静态视图。 */
            RouteCandidateDescriptor candidate,
            /** 候选实时运行态快照。 */
            CandidateRuntimeSnapshot runtime,
            /** 融合后的三层能力画像。 */
            ModelCapabilityProfile profile,
            /** 任务领域有效能力分（0~100）。 */
            double effectiveCapability,
            /** 不含粘性折扣的基准估算费用（CNY 分；未定价为空）。 */
            Double baseCostFen
    ) {
    }

    /** 质量门槛预筛结果（零粘性依赖，供动态粘性仅在同档达标子集内计算中位延迟与退避）。 */
    public record QualityGateSelection(
            /** 生效质量档位（已结合路由组最低能力档位保底）。 */
            ComplexityTier effectiveQualityTier,
            /** 通过质量门槛的同档候选快照列表。 */
            List<GatePassedCandidate> passed,
            /** 未通过质量门槛被淘汰的候选记录（原因码 {@link #REASON_BELOW_QUALITY_GATE}）。 */
            List<HardConstraintFilter.RejectedCandidate> gateRejected,
            /** 是否触发了 Top 10 分带质量门槛放宽。 */
            boolean gateRelaxed
    ) {
        /** 返回通过质量门槛的候选描述列表（保持原序）。 */
        public List<RouteCandidateDescriptor> passedDescriptors() {
            if (passed == null || passed.isEmpty()) {
                return List.of();
            }
            List<RouteCandidateDescriptor> descriptors = new ArrayList<>(passed.size());
            for (GatePassedCandidate item : passed) {
                descriptors.add(item.candidate());
            }
            return List.copyOf(descriptors);
        }

        /** 判断指定服务 ID 是否位于质量门槛达标子集内。 */
        public boolean containsServiceId(Long serviceId) {
            if (serviceId == null || passed == null || passed.isEmpty()) {
                return false;
            }
            for (GatePassedCandidate item : passed) {
                if (serviceId.equals(item.candidate().serviceId())) {
                    return true;
                }
            }
            return false;
        }
    }

    /** 评分排序完整输出（含入选排序列表与被质量门槛淘汰的诊断记录）。 */
    public record ScoringOutcome(
            /** 按综合得分降序排列的合格候选列表。 */
            List<ScoredCandidate> ranked,
            /** 未通过质量门槛被淘汰的候选记录（原因码 {@link #REASON_BELOW_QUALITY_GATE}）。 */
            List<HardConstraintFilter.RejectedCandidate> gateRejected
    ) {
    }

    /**
     * 带完整可解释四维得分明细的排序候选条目。
     */
    public record ScoredCandidate(
            /** 候选模型静态视图。 */
            RouteCandidateDescriptor candidate,
            /** 融合后的三层能力画像。 */
            ModelCapabilityProfile profile,
            /** 任务领域有效能力分（0~100）。 */
            double effectiveCapability,
            /** 估算单次调用费用（CNY 分；未定价为空）。 */
            Double estimatedCostFen,
            /** 是否属于未配置定价（UNPRICED）模型。 */
            boolean unpriced,
            /** 归一化能力分（0~1）。 */
            double capabilityScore,
            /** 归一化成本分（0~1）。 */
            double costScore,
            /** 归一化延迟分（0~1）。 */
            double latencyScore,
            /** 归一化可用性分（0~1）。 */
            double availabilityScore,
            /** 会话粘性加分。 */
            double stickinessBonus,
            /** 最终综合得分。 */
            double totalScore,
            /** 是否命中会话粘性。 */
            boolean stickyHit,
            /** 是否触发了质量门槛放宽。 */
            boolean qualityGateRelaxed
    ) {
    }
}
