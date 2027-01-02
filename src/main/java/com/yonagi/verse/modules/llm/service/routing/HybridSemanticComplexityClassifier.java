package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.modules.llm.domain.routing.ClassificationInvocationMode;
import com.yonagi.verse.modules.llm.domain.routing.ClassificationSource;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment.SemanticDiagnostic;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityClassifier;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.HeuristicComplexityClassifier;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.SemanticAnchorLookup;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.EmbeddingOutcome;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.Status;
import com.yonagi.verse.modules.llm.domain.routing.SemanticPrototypeScorer;
import com.yonagi.verse.modules.llm.domain.routing.SemanticPrototypeScorer.SemanticScoreOutcome;
import com.yonagi.verse.modules.llm.domain.routing.TaskDomain;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties.ClassifierMode;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 混合语义复杂度分类器（{@code @Primary} 包装 {@link HeuristicComplexityClassifier} 与本地 ONNX 语义原型打分）。
 *
 * <p>严格落实 L3 方案 Rev 2.1 不变量：</p>
 * <ul>
 *     <li>{@code INV-01}（真实结构硬地板）：全部融合分支最终满足 {@code finalTier >= structuralFloor}，且硬地板不含易误触中文正则；</li>
 *     <li>{@code INV-02}（不对称降级与防双重升档）：提档与地板抬升后置 {@code tierAlreadyElevated=true} 且保底置信度，杜绝末尾规则保守升档二次抬升；</li>
 *     <li>{@code INV-03}（Fail-Safe）：未就绪、超时、过载或异常均 100% 静默降级回规则结论并精确标记 {@link ClassificationSource}；</li>
 *     <li>{@code INV-04}（隔离）：{@code SHADOW_COMPARE} 热路径 0ms 同步等待、{@code TENANT_SHADOW} 不嵌套争抢、{@code DRY_RUN} 独立 1 槽信号量防噪声邻居。</li>
 * </ul>
 */
@Slf4j
@Primary
@Service
@RequiredArgsConstructor
public class HybridSemanticComplexityClassifier implements ComplexityClassifier {

    private static final double DEFAULT_ESCALATION_THRESHOLD = 0.65D;

    private final HeuristicComplexityClassifier heuristicClassifier;
    private final SemanticEmbeddingPort embeddingPort;
    private final SemanticAnchorLookup anchorLookup;
    private final SemanticPrototypeScorer prototypeScorer;
    private final LlmRoutingProperties properties;

    private volatile MeterRegistry meterRegistry;
    private volatile Semaphore dryRunSemaphore = new Semaphore(1);
    private volatile ThreadPoolExecutor shadowCompareExecutor;

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @PostConstruct
    public void initialize() {
        LlmRoutingProperties.Classifier cfg = safeCfg();
        this.dryRunSemaphore = new Semaphore(Math.max(1, cfg.getDryRunMaxConcurrency()));
        if (cfg.getMode() == ClassifierMode.SHADOW_COMPARE) {
            int queueCapacity = Math.max(8, cfg.getShadowQueueCapacity());
            AtomicInteger seq = new AtomicInteger(1);
            ThreadFactory factory = runnable -> {
                Thread t = new Thread(runnable, "verse-route-sem-shadow-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            };
            this.shadowCompareExecutor = new ThreadPoolExecutor(
                    1, 1, 60L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(queueCapacity),
                    factory,
                    (runnable, executor) -> recordShadowDropped());
        }
    }

    @PreDestroy
    public void shutdown() {
        ThreadPoolExecutor exec = this.shadowCompareExecutor;
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    @Override
    public ComplexityAssessment classify(RequestProfile profile) {
        return classify(profile, properties.getLowConfidenceEscalationThreshold(), ClassificationInvocationMode.LIVE);
    }

    @Override
    public ComplexityAssessment classify(RequestProfile profile, double escalationThreshold) {
        return classify(profile, escalationThreshold, ClassificationInvocationMode.LIVE);
    }

    @Override
    public ComplexityAssessment classify(RequestProfile profile,
                                         double escalationThreshold,
                                         ClassificationInvocationMode invocationMode) {
        long startNanos = System.nanoTime();
        double safeThreshold = Double.isFinite(escalationThreshold)
                ? Math.max(0.0D, Math.min(1.0D, escalationThreshold))
                : DEFAULT_ESCALATION_THRESHOLD;
        ClassificationInvocationMode invMode = invocationMode == null
                ? ClassificationInvocationMode.LIVE : invocationMode;
        LlmRoutingProperties.Classifier cfg = safeCfg();
        ClassifierMode mode = cfg.getMode() == null ? ClassifierMode.HEURISTIC : cfg.getMode();

        HeuristicComplexityClassifier.AssessmentDetail hDetail =
                heuristicClassifier.assessDetail(profile, safeThreshold);

        if (mode == ClassifierMode.HEURISTIC || invMode == ClassificationInvocationMode.PINNED_FAST_PATH) {
            return finalizeResult(mode, hDetail.finalAssessment(), ClassificationSource.HEURISTIC,
                    startNanos, null, "skip");
        }
        if (invMode == ClassificationInvocationMode.TENANT_SHADOW && !cfg.isApplyInTenantShadow()) {
            return finalizeResult(mode, hDetail.finalAssessment(), ClassificationSource.HEURISTIC,
                    startNanos, null, "skip");
        }
        if (mode == ClassifierMode.SHADOW_COMPARE) {
            return handleShadowCompare(profile, hDetail, cfg, invMode, startNanos);
        }
        return handleHybrid(profile, hDetail, safeThreshold, cfg, invMode, startNanos);
    }

    private ComplexityAssessment handleShadowCompare(RequestProfile profile,
                                                     HeuristicComplexityClassifier.AssessmentDetail hDetail,
                                                     LlmRoutingProperties.Classifier cfg,
                                                     ClassificationInvocationMode invMode,
                                                     long startNanos) {
        if (isShortCircuit(profile)) {
            if (invMode == ClassificationInvocationMode.LIVE) {
                recordShadowCompare("skipped", "short_circuit");
            }
            return finalizeResult(ClassifierMode.SHADOW_COMPARE, hDetail.finalAssessment(),
                    ClassificationSource.HEURISTIC, startNanos, null, "skip");
        }

        if (invMode == ClassificationInvocationMode.DRY_RUN) {
            if (!dryRunSemaphore.tryAcquire()) {
                recordFallback("overload");
                return finalizeResult(ClassifierMode.SHADOW_COMPARE, hDetail.finalAssessment(),
                        ClassificationSource.HEURISTIC_FALLBACK_OVERLOAD, startNanos, null, "skip");
            }
            try {
                SemanticEval eval = evaluateSemantic(profile, cfg);
                if (eval.fallbackSource() != null) {
                    return finalizeResult(ClassifierMode.SHADOW_COMPARE, hDetail.finalAssessment(),
                            eval.fallbackSource(), startNanos, null, "skip");
                }
                SemanticScoreOutcome score = eval.score();
                boolean abstained = isAbstained(score, cfg);
                SemanticDiagnostic diag = buildDiagnostic(true, hDetail.finalAssessment(), score, abstained);
                return finalizeResult(ClassifierMode.SHADOW_COMPARE, hDetail.finalAssessment(),
                        ClassificationSource.HEURISTIC, startNanos, diag, eval.cacheTag());
            } finally {
                dryRunSemaphore.release();
            }
        }

        // LIVE 热路径：0ms 阻塞，立即返回规则结论并向单线程有界观测队列异步提交对比任务。
        if (invMode == ClassificationInvocationMode.LIVE && isSemanticReadySafely()) {
            ThreadPoolExecutor exec = this.shadowCompareExecutor;
            if (exec != null && !exec.isShutdown()) {
                exec.execute(() -> runAsyncShadowCompare(profile, hDetail.finalAssessment(), cfg));
            }
        }
        return finalizeResult(ClassifierMode.SHADOW_COMPARE, hDetail.finalAssessment(),
                ClassificationSource.HEURISTIC, startNanos, null, "skip");
    }

    private void runAsyncShadowCompare(RequestProfile profile,
                                       ComplexityAssessment heuristic,
                                       LlmRoutingProperties.Classifier cfg) {
        try {
            SemanticEval eval = evaluateSemantic(profile, cfg);
            if (eval.fallbackSource() != null || eval.score() == null) {
                return;
            }
            SemanticScoreOutcome score = eval.score();
            if (isAbstained(score, cfg)) {
                recordFallback("abstain");
                return;
            }
            boolean agreed = score.semanticTier() == heuristic.tier();
            String direction = agreed ? "same"
                    : score.semanticTier().level() > heuristic.tier().level() ? "upgrade" : "downgrade";
            recordShadowCompare(String.valueOf(agreed), direction);
            log.debug("[llm-routing-semantic-shadow] heuristicTier={}, semanticTier={}, agreed={}, "
                            + "topSim={}, tierProb={}, anchorId={}, cache={}",
                    heuristic.tier(), score.semanticTier(), agreed,
                    score.topSimilarity(), score.tierProbability(),
                    score.matchedAnchorId(), eval.cacheTag());
        } catch (RuntimeException e) {
            recordFallback("error");
            log.debug("[llm-routing-semantic-shadow] 旁路语义对比异常: {}", e.getClass().getSimpleName());
        }
    }

    private ComplexityAssessment handleHybrid(RequestProfile profile,
                                              HeuristicComplexityClassifier.AssessmentDetail hDetail,
                                              double escalationThreshold,
                                              LlmRoutingProperties.Classifier cfg,
                                              ClassificationInvocationMode invMode,
                                              long startNanos) {
        // LIVE 与 DRY_RUN 严格执行 100% 等价的短路与融合逻辑（FINDING-03）。
        if (isShortCircuit(profile)) {
            return finalizeResult(ClassifierMode.HYBRID, hDetail.finalAssessment(),
                    ClassificationSource.HEURISTIC, startNanos, null, "skip");
        }

        boolean acquiredDryRun = false;
        if (invMode == ClassificationInvocationMode.DRY_RUN) {
            if (!dryRunSemaphore.tryAcquire()) {
                recordFallback("overload");
                return finalizeResult(ClassifierMode.HYBRID, hDetail.finalAssessment(),
                        ClassificationSource.HEURISTIC_FALLBACK_OVERLOAD, startNanos, null, "skip");
            }
            acquiredDryRun = true;
        }

        try {
            SemanticEval eval = evaluateSemantic(profile, cfg);
            if (eval.fallbackSource() != null) {
                return finalizeResult(ClassifierMode.HYBRID, hDetail.finalAssessment(),
                        eval.fallbackSource(), startNanos, null, "skip");
            }
            SemanticScoreOutcome score = eval.score();
            if (isAbstained(score, cfg)) {
                recordFallback("abstain");
                SemanticDiagnostic diag = buildDiagnostic(false, hDetail.finalAssessment(), score, true);
                return finalizeResult(ClassifierMode.HYBRID, hDetail.finalAssessment(),
                        ClassificationSource.HEURISTIC_SEMANTIC_ABSTAIN, startNanos, diag, eval.cacheTag());
            }

            ComplexityAssessment fused = fuse(profile, hDetail, score, escalationThreshold, cfg);
            SemanticDiagnostic diag = buildDiagnostic(false, hDetail.finalAssessment(), score, false);
            return finalizeResult(ClassifierMode.HYBRID, fused,
                    ClassificationSource.SEMANTIC_HYBRID, startNanos, diag, eval.cacheTag());
        } finally {
            if (acquiredDryRun) {
                dryRunSemaphore.release();
            }
        }
    }

    /**
     * 核心混合融合算法（严格满足 INV-01 结构硬地板、INV-02 不对称门控与 FINDING-10 防双重升档）。
     */
    ComplexityAssessment fuse(RequestProfile profile,
                              HeuristicComplexityClassifier.AssessmentDetail hDetail,
                              SemanticScoreOutcome s,
                              double escalationThreshold,
                              LlmRoutingProperties.Classifier cfg) {
        ComplexityTier floor = structuralFloor(profile);
        ComplexityTier hBaseTier = hDetail.baseTier();
        int hScore = hDetail.rawScore();
        double hBaseConf = hDetail.baseConfidence();
        ComplexityTier sTier = s.semanticTier();

        double minSim = cfg.getMinSimilarity();
        double denom = Math.max(1.0E-6D, 1.0D - minSim);
        double normSim = clamp((s.topSimilarity() - minSim) / denom, 0.0D, 1.0D);
        double sConf = clamp(0.45D * s.tierProbability() + 0.55D * normSim, 0.55D, 0.95D);

        ComplexityTier fusedTier;
        double fusedConf;
        int fusedScore;
        boolean tierAlreadyElevated = false;

        if (sTier.level() > hBaseTier.level()) {
            // 语义提档（中等门槛，优先消除短文本隐式难题 Under-routing）
            if (s.topSimilarity() >= cfg.getUpgradeMinSimilarity()
                    && s.tierProbability() >= cfg.getUpgradeMinProb()) {
                fusedTier = sTier;
                fusedConf = Math.max(escalationThreshold, sConf);
                fusedScore = Math.max(hScore, tierMidpoint(fusedTier));
                tierAlreadyElevated = true;
            } else {
                fusedTier = hBaseTier;
                fusedConf = hBaseConf;
                fusedScore = hScore;
            }
        } else if (sTier == hBaseTier) {
            // 规则与语义一致：仅在未跌破硬地板时允许提升置信度以减少无谓保守升档
            fusedTier = hBaseTier;
            fusedScore = hScore;
            fusedConf = hBaseTier.level() >= floor.level()
                    ? Math.max(hBaseConf, sConf)
                    : hBaseConf;
        } else {
            // 语义降档：最多降 1 档、绝不低于结构硬地板、且必须同时满足三重高门槛（INV-02）
            if (s.topSimilarity() >= cfg.getDowngradeMinSimilarity()
                    && s.tierProbability() >= cfg.getDowngradeMinProb()
                    && s.margin() >= cfg.getDowngradeMinMargin()) {
                ComplexityTier steppedDown = stepDownOne(hBaseTier);
                fusedTier = steppedDown.level() >= floor.level() ? steppedDown : floor;
                fusedConf = Math.max(escalationThreshold, sConf);
                fusedScore = Math.min(hScore, tierMidpoint(fusedTier));
            } else {
                fusedTier = hBaseTier;
                fusedConf = hBaseConf;
                fusedScore = hScore;
            }
        }

        // 全分支统一强制真实结构硬地板（INV-01），抬升后禁止末尾再叠加二次保守升档（FINDING-10）
        if (fusedTier.level() < floor.level()) {
            fusedTier = floor;
            fusedConf = Math.max(fusedConf, escalationThreshold);
            fusedScore = Math.max(fusedScore, tierMidpoint(floor));
            tierAlreadyElevated = true;
        }

        boolean escalated = false;
        ComplexityTier finalTier = fusedTier;
        if (!tierAlreadyElevated && fusedConf < escalationThreshold && fusedTier != ComplexityTier.L4_REASONING) {
            finalTier = fusedTier.escalateOne();
            escalated = true;
        }

        TaskDomain finalDomain = fuseDomain(profile, hDetail.domain(), s, cfg);
        return new ComplexityAssessment(finalTier, finalDomain, fusedScore, fusedConf, escalated);
    }

    private TaskDomain fuseDomain(RequestProfile profile,
                                  TaskDomain heuristicDomain,
                                  SemanticScoreOutcome s,
                                  LlmRoutingProperties.Classifier cfg) {
        if (profile.explicitReasoningEffort()) {
            return TaskDomain.REASONING;
        }
        if (profile.codeSignalScore() >= 60) {
            return TaskDomain.CODING;
        }
        if (s.semanticDomain() != null
                && s.domainSimilarity() >= cfg.getDomainMinSimilarity()
                && s.domainProbability() >= cfg.getDomainMinProb()) {
            return s.semanticDomain();
        }
        return heuristicDomain;
    }

    /**
     * 真实确定性结构硬地板（绝不包含易误触中文正则关键词，如“证明”“定理”）。
     */
    static ComplexityTier structuralFloor(RequestProfile profile) {
        if (profile.explicitReasoningEffort()) {
            return ComplexityTier.L4_REASONING;
        }
        if (profile.hasToolRoleHistory()
                || profile.toolCount() >= 3
                || profile.estimatedInputTokens() >= 8_000L
                || (profile.codeSignalScore() >= 60 && profile.estimatedInputTokens() >= 1_500L)) {
            return ComplexityTier.L3_COMPLEX;
        }
        if (profile.estimatedInputTokens() >= 2_000L
                || profile.hasMultimodalContent()
                || profile.toolCount() >= 1) {
            return ComplexityTier.L2_MODERATE;
        }
        return ComplexityTier.L1_SIMPLE;
    }

    private static boolean isShortCircuit(RequestProfile profile) {
        return profile == null
                || profile.explicitReasoningEffort()
                || profile.semanticText() == null
                || profile.semanticText().isBlank();
    }

    private SemanticEval evaluateSemantic(RequestProfile profile, LlmRoutingProperties.Classifier cfg) {
        try {
            if (!isSemanticReady()) {
                recordFallback("unavailable");
                return SemanticEval.fallback(ClassificationSource.HEURISTIC_FALLBACK_UNAVAILABLE);
            }
            EmbeddingOutcome outcome = embeddingPort.embed(profile.semanticText(), cfg.getTimeoutMs());
            if (outcome == null || outcome.status() != Status.OK || outcome.vector() == null) {
                Status st = outcome == null ? Status.ERROR : outcome.status();
                return switch (st) {
                    case UNAVAILABLE -> {
                        recordFallback("unavailable");
                        yield SemanticEval.fallback(ClassificationSource.HEURISTIC_FALLBACK_UNAVAILABLE);
                    }
                    case OVERLOAD -> {
                        recordFallback("overload");
                        yield SemanticEval.fallback(ClassificationSource.HEURISTIC_FALLBACK_OVERLOAD);
                    }
                    case TIMEOUT -> {
                        recordFallback("timeout");
                        yield SemanticEval.fallback(ClassificationSource.HEURISTIC_FALLBACK_TIMEOUT);
                    }
                    default -> {
                        recordFallback("error");
                        yield SemanticEval.fallback(ClassificationSource.HEURISTIC_FALLBACK_ERROR);
                    }
                };
            }
            SemanticScoreOutcome score = prototypeScorer.score(
                    outcome.vector(), anchorLookup.anchors(), cfg.getTopK(), cfg.getSoftmaxTemperature());
            return new SemanticEval(score, null, outcome.cacheHit() ? "hit" : "miss");
        } catch (RuntimeException e) {
            recordFallback("error");
            log.warn("[llm-routing-semantic] 语义分类评估异常，安全降级回启发式规则", e);
            return SemanticEval.fallback(ClassificationSource.HEURISTIC_FALLBACK_ERROR);
        }
    }

    private boolean isSemanticReady() {
        return embeddingPort != null && embeddingPort.isReady()
                && anchorLookup != null && anchorLookup.isReady();
    }

    private boolean isSemanticReadySafely() {
        try {
            return isSemanticReady();
        } catch (RuntimeException e) {
            recordFallback("error");
            log.warn("[llm-routing-semantic] 检查语义引擎就绪状态异常，跳过旁路对比", e);
            return false;
        }
    }

    private static boolean isAbstained(SemanticScoreOutcome score, LlmRoutingProperties.Classifier cfg) {
        return score == null || score.abstained()
                || score.semanticTier() == null
                || score.topSimilarity() < cfg.getMinSimilarity();
    }

    private static SemanticDiagnostic buildDiagnostic(boolean observedOnly,
                                                      ComplexityAssessment heuristic,
                                                      SemanticScoreOutcome score,
                                                      boolean abstained) {
        if (score == null) {
            return new SemanticDiagnostic(
                    observedOnly,
                    heuristic.tier(),
                    heuristic.domain(),
                    null,
                    null,
                    false,
                    0.0D,
                    0.0D,
                    0.0D,
                    null,
                    null,
                    true);
        }
        boolean agreed = !abstained && score.semanticTier() == heuristic.tier();
        return new SemanticDiagnostic(
                observedOnly,
                heuristic.tier(),
                heuristic.domain(),
                score.semanticTier(),
                score.semanticDomain(),
                agreed,
                round4(score.topSimilarity()),
                round4(score.tierProbability()),
                round4(score.margin()),
                score.matchedAnchorId(),
                score.matchedAnchorCategory(),
                abstained);
    }

    private ComplexityAssessment finalizeResult(ClassifierMode mode,
                                                ComplexityAssessment base,
                                                ClassificationSource source,
                                                long startNanos,
                                                SemanticDiagnostic diagnostic,
                                                String cacheTag) {
        long elapsedNanos = Math.max(0L, System.nanoTime() - startNanos);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        ComplexityAssessment result = new ComplexityAssessment(
                base.tier(), base.domain(), base.rawScore(), base.confidence(), base.escalated(),
                source, elapsedMs, diagnostic);
        recordDecisionAndLatency(mode, result, elapsedNanos, cacheTag);
        return result;
    }

    private void recordDecisionAndLatency(ClassifierMode mode,
                                          ComplexityAssessment assessment,
                                          long elapsedNanos,
                                          String cacheTag) {
        MeterRegistry registry = this.meterRegistry;
        if (registry == null) {
            return;
        }
        registry.counter("verse.llm.routing.classifier.decision",
                "mode", mode.name(),
                "source", assessment.source().name(),
                "tier", assessment.tier().name(),
                "domain", assessment.domain().name()).increment();
        registry.timer("verse.llm.routing.classifier.latency",
                "mode", mode.name(),
                "source", assessment.source().name(),
                "cache", cacheTag).record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    private void recordFallback(String reason) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.classifier.fallback", "reason", reason).increment();
        }
    }

    private void recordShadowCompare(String agreed, String direction) {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.classifier.shadow.compare",
                    "agreed", agreed, "direction", direction).increment();
        }
    }

    private void recordShadowDropped() {
        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("verse.llm.routing.classifier.shadow.dropped").increment();
        }
    }

    private LlmRoutingProperties.Classifier safeCfg() {
        LlmRoutingProperties.Classifier cfg = properties == null ? null : properties.getClassifier();
        return cfg == null ? new LlmRoutingProperties.Classifier() : cfg;
    }

    private static ComplexityTier stepDownOne(ComplexityTier tier) {
        return switch (tier) {
            case L4_REASONING -> ComplexityTier.L3_COMPLEX;
            case L3_COMPLEX -> ComplexityTier.L2_MODERATE;
            case L2_MODERATE, L1_SIMPLE -> ComplexityTier.L1_SIMPLE;
        };
    }

    private static int tierMidpoint(ComplexityTier tier) {
        return switch (tier) {
            case L1_SIMPLE -> 15;
            case L2_MODERATE -> 40;
            case L3_COMPLEX -> 68;
            case L4_REASONING -> 90;
        };
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double round4(double value) {
        return Double.isFinite(value) ? Math.round(value * 10_000.0D) / 10_000.0D : 0.0D;
    }

    private record SemanticEval(
            SemanticScoreOutcome score,
            ClassificationSource fallbackSource,
            String cacheTag) {

        static SemanticEval fallback(ClassificationSource source) {
            return new SemanticEval(null, source, "skip");
        }
    }
}
