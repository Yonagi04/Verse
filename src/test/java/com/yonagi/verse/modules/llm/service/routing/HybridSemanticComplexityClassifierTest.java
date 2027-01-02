package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.domain.routing.ClassificationInvocationMode;
import com.yonagi.verse.modules.llm.domain.routing.ClassificationSource;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.HeuristicComplexityClassifier;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.SemanticAnchor;
import com.yonagi.verse.modules.llm.domain.routing.SemanticAnchorLookup;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.EmbeddingOutcome;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.Status;
import com.yonagi.verse.modules.llm.domain.routing.SemanticPrototypeScorer;
import com.yonagi.verse.modules.llm.domain.routing.TaskDomain;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties.ClassifierMode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HybridSemanticComplexityClassifierTest {

    private HeuristicComplexityClassifier heuristic;
    private SemanticEmbeddingPort embeddingPort;
    private SemanticAnchorLookup anchorLookup;
    private LlmRoutingProperties properties;
    private SimpleMeterRegistry meterRegistry;
    private HybridSemanticComplexityClassifier classifier;

    // 4 维正交锚点：[1,0,0,0]=L1/GENERAL, [0,1,0,0]=L2/CODING, [0,0,1,0]=L3/CODING, [0,0,0,1]=L4/REASONING
    private List<SemanticAnchor> orthogonalAnchors;

    @BeforeEach
    void setUp() {
        heuristic = new HeuristicComplexityClassifier();
        embeddingPort = mock(SemanticEmbeddingPort.class);
        anchorLookup = mock(SemanticAnchorLookup.class);
        properties = new LlmRoutingProperties();
        orthogonalAnchors = List.of(
                new SemanticAnchor("a-l1", "日常问答", ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 1.0D,
                        new float[]{1F, 0F, 0F, 0F}),
                new SemanticAnchor("a-l2", "单函数脚本", ComplexityTier.L2_MODERATE, TaskDomain.CODING, 1.0D,
                        new float[]{0F, 1F, 0F, 0F}),
                new SemanticAnchor("a-l3", "架构与并发", ComplexityTier.L3_COMPLEX, TaskDomain.CODING, 1.0D,
                        new float[]{0F, 0F, 1F, 0F}),
                new SemanticAnchor("a-l4", "数学证明", ComplexityTier.L4_REASONING, TaskDomain.REASONING, 1.0D,
                        new float[]{0F, 0F, 0F, 1F})
        );
        when(embeddingPort.isReady()).thenReturn(true);
        when(anchorLookup.isReady()).thenReturn(true);
        when(anchorLookup.anchors()).thenReturn(orthogonalAnchors);

        classifier = new HybridSemanticComplexityClassifier(
                heuristic, embeddingPort, anchorLookup, new SemanticPrototypeScorer(), properties);
        meterRegistry = new SimpleMeterRegistry();
        classifier.setMeterRegistry(meterRegistry);
        classifier.initialize();
    }

    @AfterEach
    void tearDown() {
        classifier.shutdown();
    }

    @Test
    void heuristicModeDelegatesWithoutTouchingEmbeddingPort() {
        properties.getClassifier().setMode(ClassifierMode.HEURISTIC);
        RequestProfile profile = simpleProfile("用拉格朗日乘数法证明柯西不等式", 30L, false, 0, 0, 0, false);

        ComplexityAssessment out = classifier.classify(profile, 0.65D, ClassificationInvocationMode.LIVE);

        assertEquals(ClassificationSource.HEURISTIC, out.source());
        assertNull(out.semantic());
        verify(embeddingPort, never()).embed(anyString(), anyLong());
    }

    @Test
    void hybridUpgradesShortImplicitHardPromptWithoutDoubleEscalation() {
        properties.getClassifier().setMode(ClassifierMode.HYBRID);
        // 规则视为 L1_SIMPLE，语义以中等相似度 (0.72) 与概率 (~0.65+) 识别为 L2_MODERATE / CODING
        // FINDING-10 回归：绝不可因 normSim 偏低触发二次升档至 L3_COMPLEX！
        RequestProfile profile = simpleProfile("写一个快速排序并处理重复元素", 30L, false, 0, 0, 0, false);
        // 构造向量与 L2(0.72) 与 L1(0.60) 形成中等相似度与 ~0.77 概率
        float[] vec = SemanticPrototypeScorer.l2Normalize(new float[]{0.60F, 0.72F, 0.0F, 0.0F});
        when(embeddingPort.embed(anyString(), anyLong())).thenReturn(EmbeddingOutcome.ok(vec, false, 6L));

        ComplexityAssessment out = classifier.classify(profile, 0.65D, ClassificationInvocationMode.LIVE);

        assertEquals(ClassificationSource.SEMANTIC_HYBRID, out.source());
        assertEquals(ComplexityTier.L2_MODERATE, out.tier(), "常规语义提档必须停在 L2，严禁二次升档至 L3");
        assertEquals(TaskDomain.CODING, out.domain());
        assertFalse(out.escalated());
        assertNotNull(out.semantic());
        assertEquals("a-l2", out.semantic().matchedAnchorId());
    }

    @Test
    void hybridEnforcesStructuralFloorOnMultimodalAndLongContextWithoutDoubleEscalation() {
        properties.getClassifier().setMode(ClassifierMode.HYBRID);
        // FINDING-10 反例 B：图片 + "这是什么？"（tokens=1027 -> +12, multimodal +8 -> score=20, 规则 L1->L2）
        // 语义看短文本必判 L1_SIMPLE (sim=0.95)，但 structuralFloor=L2_MODERATE，最终必须稳态为 L2_MODERATE 而非 L1 或 L3！
        RequestProfile multimodalShort = simpleProfile("这是什么？", 1_027L, true, 0, 0, 0, false);
        when(embeddingPort.embed(anyString(), anyLong()))
                .thenReturn(EmbeddingOutcome.ok(new float[]{1F, 0F, 0F, 0F}, false, 5L));

        ComplexityAssessment mmOut = classifier.classify(multimodalShort, 0.65D, ClassificationInvocationMode.LIVE);
        assertEquals(ClassificationSource.SEMANTIC_HYBRID, mmOut.source());
        assertEquals(ComplexityTier.L2_MODERATE, mmOut.tier(), "多模态短文本必须受 L2 地板保护且不二次升档至 L3");
        assertFalse(mmOut.escalated());

        // FINDING-03 反例 A：超长上下文 8500 tokens（规则 baseTier=L2，语义也判 L2）必须受 L3 硬地板保护
        RequestProfile longContext = simpleProfile("请总结上面的文档内容", 8_500L, false, 0, 0, 0, false);
        when(embeddingPort.embed(anyString(), anyLong()))
                .thenReturn(EmbeddingOutcome.ok(new float[]{0F, 1F, 0F, 0F}, false, 5L));
        ComplexityAssessment longOut = classifier.classify(longContext, 0.65D, ClassificationInvocationMode.LIVE);
        assertEquals(ComplexityTier.L3_COMPLEX, longOut.tier(), "8500 tokens 必须强制落于 L3 硬地板");
    }

    @Test
    void hybridAllowsHighConfidenceOneStepDowngradeOnKeywordFalsePositiveWithoutBounceBack() {
        properties.getClassifier().setMode(ClassifierMode.HYBRID);
        // 模拟 "帮我写一份在职证明" 命中中文正则 reasoningSignalScore=55 -> 规则给出 L4_REASONING
        // 语义以极高相似度(0.95)与高概率、大 Margin 识别为 L1_SIMPLE -> 允许降 1 档至 L3_COMPLEX 且不反向升回 L4
        RequestProfile falsePositive = simpleProfile("帮我写一份在职证明", 20L, false, 0, 0, 55, false);
        when(embeddingPort.embed(anyString(), anyLong()))
                .thenReturn(EmbeddingOutcome.ok(new float[]{1F, 0F, 0F, 0F}, false, 4L));

        ComplexityAssessment out = classifier.classify(falsePositive, 0.65D, ClassificationInvocationMode.LIVE);
        assertEquals(ClassificationSource.SEMANTIC_HYBRID, out.source());
        assertEquals(ComplexityTier.L3_COMPLEX, out.tier(), "高置信降档最多降 1 档（L4->L3）且不再被反弹");
        assertFalse(out.escalated());
        assertTrue(out.rawScore() <= 68);

        // DRY_RUN 与 LIVE 在 HYBRID 下必须完全等价（无分裂）
        ComplexityAssessment dryOut = classifier.classify(falsePositive, 0.65D, ClassificationInvocationMode.DRY_RUN);
        assertEquals(out.tier(), dryOut.tier());
        assertEquals(out.domain(), dryOut.domain());
    }

    @Test
    void hybridFallsBackGracefullyOnAbstainTimeoutOverloadUnavailableAndShortCircuitsExplicitReasoning() {
        properties.getClassifier().setMode(ClassifierMode.HYBRID);
        RequestProfile normal = simpleProfile("随机乱码字符串 x8q9z2", 20L, false, 0, 0, 0, false);

        // 1) 低相似度弃权
        float[] lowSim = new float[]{0.30F, 0.30F, 0.30F, 0.30F};
        when(embeddingPort.embed(anyString(), anyLong())).thenReturn(EmbeddingOutcome.ok(lowSim, false, 3L));
        ComplexityAssessment abstainOut = classifier.classify(normal, 0.65D, ClassificationInvocationMode.LIVE);
        assertEquals(ClassificationSource.HEURISTIC_SEMANTIC_ABSTAIN, abstainOut.source());
        assertNotNull(abstainOut.semantic());
        assertTrue(abstainOut.semantic().abstained());

        // 2) 超时 / 过载 / 异常 / 未就绪均静默回退规则
        when(embeddingPort.embed(anyString(), anyLong())).thenReturn(EmbeddingOutcome.failed(Status.TIMEOUT, 35L));
        assertEquals(ClassificationSource.HEURISTIC_FALLBACK_TIMEOUT,
                classifier.classify(normal, 0.65D, ClassificationInvocationMode.LIVE).source());

        when(embeddingPort.embed(anyString(), anyLong())).thenReturn(EmbeddingOutcome.failed(Status.OVERLOAD, 0L));
        assertEquals(ClassificationSource.HEURISTIC_FALLBACK_OVERLOAD,
                classifier.classify(normal, 0.65D, ClassificationInvocationMode.LIVE).source());

        when(embeddingPort.embed(anyString(), anyLong())).thenReturn(EmbeddingOutcome.failed(Status.ERROR, 2L));
        assertEquals(ClassificationSource.HEURISTIC_FALLBACK_ERROR,
                classifier.classify(normal, 0.65D, ClassificationInvocationMode.LIVE).source());

        when(embeddingPort.isReady()).thenReturn(false);
        assertEquals(ClassificationSource.HEURISTIC_FALLBACK_UNAVAILABLE,
                classifier.classify(normal, 0.65D, ClassificationInvocationMode.LIVE).source());

        // 3) 显式 reasoning_effort 在 LIVE 与 DRY_RUN 均短路跳过 ONNX
        when(embeddingPort.isReady()).thenReturn(true);
        RequestProfile explicitReason = simpleProfile("推导公式", 30L, false, 0, 0, 0, true);
        ComplexityAssessment shortOut = classifier.classify(explicitReason, 0.65D, ClassificationInvocationMode.DRY_RUN);
        assertEquals(ClassificationSource.HEURISTIC, shortOut.source());
        assertEquals(ComplexityTier.L4_REASONING, shortOut.tier());
    }

    @Test
    void shadowCompareDoesNotBlockLiveSyncsDryRunAndSkipsTenantShadow() throws InterruptedException {
        classifier.shutdown();
        properties.getClassifier().setMode(ClassifierMode.SHADOW_COMPARE);
        classifier = new HybridSemanticComplexityClassifier(
                heuristic, embeddingPort, anchorLookup, new SemanticPrototypeScorer(), properties);
        meterRegistry = new SimpleMeterRegistry();
        classifier.setMeterRegistry(meterRegistry);
        classifier.initialize();

        CountDownLatch asyncShadowRan = new CountDownLatch(1);
        when(embeddingPort.embed(anyString(), anyLong())).thenAnswer(inv -> {
            asyncShadowRan.countDown();
            return EmbeddingOutcome.ok(new float[]{0F, 0F, 0F, 1F}, false, 8L);
        });

        RequestProfile prompt = simpleProfile("用拉格朗日乘数法推导不等式", 25L, false, 0, 0, 0, false);

        // 1) TENANT_SHADOW 不触发 ONNX 与分类器旁路观测
        ComplexityAssessment tenantShadowOut = classifier.classify(prompt, 0.65D, ClassificationInvocationMode.TENANT_SHADOW);
        assertEquals(ClassificationSource.HEURISTIC, tenantShadowOut.source());
        assertNull(tenantShadowOut.semantic());
        verify(embeddingPort, never()).embed(anyString(), anyLong());

        // 2) LIVE 立即返回规则结果并异步触发旁路观测
        ComplexityAssessment liveOut = classifier.classify(prompt, 0.65D, ClassificationInvocationMode.LIVE);
        assertEquals(ClassificationSource.HEURISTIC, liveOut.source());
        assertEquals(ComplexityTier.L1_SIMPLE, liveOut.tier());
        assertNull(liveOut.semantic());
        assertTrue(asyncShadowRan.await(3, TimeUnit.SECONDS), "LIVE SHADOW_COMPARE 应异步执行语义对比");

        // 3) DRY_RUN 同步返回规则主结果 + observedOnly=true 的 semanticInsight 对比明细
        ComplexityAssessment dryOut = classifier.classify(prompt, 0.65D, ClassificationInvocationMode.DRY_RUN);
        assertEquals(ClassificationSource.HEURISTIC, dryOut.source());
        assertEquals(ComplexityTier.L1_SIMPLE, dryOut.tier());
        assertNotNull(dryOut.semantic());
        assertTrue(dryOut.semantic().observedOnly());
        assertEquals(ComplexityTier.L4_REASONING, dryOut.semantic().semanticTier());
        assertFalse(dryOut.semantic().agreedWithHeuristic());
    }

    @Test
    void syncPathsIsolateUnexpectedRuntimeExceptionPreservingHeuristicAndRecordingFallbackError() {
        // 规则判定为 L3_COMPLEX / CODING，验证同步路径捕获意外 RuntimeException 后完整保留规则结论（不逃逸被覆写为 L2_MODERATE）
        RequestProfile complexCoding = simpleProfile(
                "设计高并发分布式任务调度系统", 2_000L, false, 3, 70, 0, false);
        ComplexityAssessment expectedHeuristic = heuristic.classify(complexCoding, 0.65D);
        assertEquals(ComplexityTier.L3_COMPLEX, expectedHeuristic.tier());
        assertEquals(TaskDomain.CODING, expectedHeuristic.domain());

        // 1) HYBRID LIVE：embeddingPort 抛出意外 RuntimeException
        properties.getClassifier().setMode(ClassifierMode.HYBRID);
        doThrow(new IllegalStateException("onnx runtime boom")).when(embeddingPort).embed(anyString(), anyLong());
        ComplexityAssessment hybridLive = classifier.classify(complexCoding, 0.65D, ClassificationInvocationMode.LIVE);
        assertEquals(ClassificationSource.HEURISTIC_FALLBACK_ERROR, hybridLive.source());
        assertEquals(expectedHeuristic.tier(), hybridLive.tier());
        assertEquals(expectedHeuristic.domain(), hybridLive.domain());
        assertNull(hybridLive.semantic());

        // 2) HYBRID DRY_RUN：anchorLookup.anchors 抛出意外 RuntimeException，且信号量必须释放
        doReturn(EmbeddingOutcome.ok(new float[]{0F, 0F, 1F, 0F}, false, 3L))
                .when(embeddingPort).embed(anyString(), anyLong());
        doThrow(new RuntimeException("anchor lookup failure")).when(anchorLookup).anchors();
        ComplexityAssessment hybridDryRun = classifier.classify(
                complexCoding, 0.65D, ClassificationInvocationMode.DRY_RUN);
        assertEquals(ClassificationSource.HEURISTIC_FALLBACK_ERROR, hybridDryRun.source());
        assertEquals(expectedHeuristic.tier(), hybridDryRun.tier());
        assertEquals(expectedHeuristic.domain(), hybridDryRun.domain());

        // 3) SHADOW_COMPARE DRY_RUN：prototypeScorer 抛出意外 RuntimeException（顺便验证前一步 DRY_RUN 已释放信号量）
        classifier.shutdown();
        properties.getClassifier().setMode(ClassifierMode.SHADOW_COMPARE);
        SemanticPrototypeScorer failingScorer = mock(SemanticPrototypeScorer.class);
        doReturn(orthogonalAnchors).when(anchorLookup).anchors();
        doThrow(new IllegalArgumentException("scorer failure")).when(failingScorer)
                .score(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList(),
                        org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyDouble());
        classifier = new HybridSemanticComplexityClassifier(
                heuristic, embeddingPort, anchorLookup, failingScorer, properties);
        classifier.setMeterRegistry(meterRegistry);
        classifier.initialize();

        ComplexityAssessment shadowDryRun = classifier.classify(
                complexCoding, 0.65D, ClassificationInvocationMode.DRY_RUN);
        assertEquals(ClassificationSource.HEURISTIC_FALLBACK_ERROR, shadowDryRun.source());
        assertEquals(expectedHeuristic.tier(), shadowDryRun.tier());
        assertEquals(expectedHeuristic.domain(), shadowDryRun.domain());

        // 4) SHADOW_COMPARE LIVE：isReady() 抛出异常时同样隔离并保留规则结果
        doThrow(new IllegalStateException("ready probe failed")).when(embeddingPort).isReady();
        ComplexityAssessment shadowLive = classifier.classify(
                complexCoding, 0.65D, ClassificationInvocationMode.LIVE);
        assertEquals(ClassificationSource.HEURISTIC, shadowLive.source());
        assertEquals(expectedHeuristic.tier(), shadowLive.tier());
        assertEquals(expectedHeuristic.domain(), shadowLive.domain());

        Counter errorCounter = meterRegistry.find("verse.llm.routing.classifier.fallback")
                .tag("reason", "error")
                .counter();
        assertNotNull(errorCounter);
        assertEquals(4.0D, errorCounter.count());
    }

    @Test
    void buildDiagnosticHandlesNullScoreOutcomeWithoutNpeInHybridAndShadowDryRun() {
        RequestProfile prompt = simpleProfile("普通业务问题", 30L, false, 0, 0, 0, false);
        SemanticPrototypeScorer nullScorer = mock(SemanticPrototypeScorer.class);
        when(embeddingPort.embed(anyString(), anyLong()))
                .thenReturn(EmbeddingOutcome.ok(new float[]{1F, 0F, 0F, 0F}, false, 2L));
        when(nullScorer.score(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(null);

        classifier.shutdown();
        properties.getClassifier().setMode(ClassifierMode.HYBRID);
        classifier = new HybridSemanticComplexityClassifier(
                heuristic, embeddingPort, anchorLookup, nullScorer, properties);
        classifier.setMeterRegistry(meterRegistry);
        classifier.initialize();

        ComplexityAssessment hybridOut = classifier.classify(prompt, 0.65D, ClassificationInvocationMode.LIVE);
        assertEquals(ClassificationSource.HEURISTIC_SEMANTIC_ABSTAIN, hybridOut.source());
        assertNotNull(hybridOut.semantic());
        assertTrue(hybridOut.semantic().abstained());
        assertNull(hybridOut.semantic().semanticTier());
        assertFalse(hybridOut.semantic().agreedWithHeuristic());

        properties.getClassifier().setMode(ClassifierMode.SHADOW_COMPARE);
        ComplexityAssessment shadowDryOut = classifier.classify(prompt, 0.65D, ClassificationInvocationMode.DRY_RUN);
        assertEquals(ClassificationSource.HEURISTIC, shadowDryOut.source());
        assertNotNull(shadowDryOut.semantic());
        assertTrue(shadowDryOut.semantic().observedOnly());
        assertTrue(shadowDryOut.semantic().abstained());
        assertNull(shadowDryOut.semantic().semanticTier());
        assertFalse(shadowDryOut.semantic().agreedWithHeuristic());
    }

    @Test
    void dryRunSemaphoreContentionReturnsOverloadInHybridAndShadowCompareWithoutBlocking()
            throws InterruptedException {
        RequestProfile prompt = simpleProfile("分析微服务限流设计", 30L, false, 0, 0, 0, false);

        for (ClassifierMode mode : List.of(ClassifierMode.HYBRID, ClassifierMode.SHADOW_COMPARE)) {
            classifier.shutdown();
            properties.getClassifier().setMode(mode);
            properties.getClassifier().setDryRunMaxConcurrency(1);
            classifier = new HybridSemanticComplexityClassifier(
                    heuristic, embeddingPort, anchorLookup, new SemanticPrototypeScorer(), properties);
            meterRegistry = new SimpleMeterRegistry();
            classifier.setMeterRegistry(meterRegistry);
            classifier.initialize();

            CountDownLatch firstEnteredEmbed = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            AtomicInteger embedCalls = new AtomicInteger();
            doReturn(true).when(embeddingPort).isReady();
            when(embeddingPort.embed(anyString(), anyLong())).thenAnswer(inv -> {
                embedCalls.incrementAndGet();
                firstEnteredEmbed.countDown();
                releaseFirst.await(3, TimeUnit.SECONDS);
                return EmbeddingOutcome.ok(new float[]{0F, 0F, 1F, 0F}, false, 5L);
            });

            AtomicReference<ComplexityAssessment> firstResult = new AtomicReference<>();
            Thread firstDryRun = new Thread(() -> firstResult.set(
                    classifier.classify(prompt, 0.65D, ClassificationInvocationMode.DRY_RUN)));
            firstDryRun.start();
            assertTrue(firstEnteredEmbed.await(2, TimeUnit.SECONDS));

            // 第 2 个并发 DRY_RUN 竞争 1 槽信号量失败：立即返回 HEURISTIC_FALLBACK_OVERLOAD 且不进入 embed
            ComplexityAssessment secondDryRun = classifier.classify(
                    prompt, 0.65D, ClassificationInvocationMode.DRY_RUN);
            assertEquals(ClassificationSource.HEURISTIC_FALLBACK_OVERLOAD, secondDryRun.source());
            assertNull(secondDryRun.semantic());
            assertEquals(1, embedCalls.get(), "信号量竞争拒绝时不得发起第 2 次语义嵌入调用");

            Counter overloadCounter = meterRegistry.find("verse.llm.routing.classifier.fallback")
                    .tag("reason", "overload")
                    .counter();
            assertNotNull(overloadCounter);
            assertEquals(1.0D, overloadCounter.count());

            releaseFirst.countDown();
            firstDryRun.join(2_000L);
            assertNotNull(firstResult.get());

            // 信号量释放后后续 DRY_RUN 恢复正常
            doReturn(EmbeddingOutcome.ok(new float[]{0F, 0F, 1F, 0F}, false, 2L))
                    .when(embeddingPort).embed(anyString(), anyLong());
            ComplexityAssessment recovered = classifier.classify(
                    prompt, 0.65D, ClassificationInvocationMode.DRY_RUN);
            assertEquals(mode == ClassifierMode.HYBRID
                    ? ClassificationSource.SEMANTIC_HYBRID : ClassificationSource.HEURISTIC, recovered.source());
            assertNotNull(recovered.semantic());
        }
    }

    @Test
    void hybridProtectsStrongCodingDomainFromSemanticDomainOverride() {
        properties.getClassifier().setMode(ClassifierMode.HYBRID);
        // codeSignalScore = 70 (>= 60)：即便语义以 1.0 相似度命中 L4_REASONING / REASONING，领域仍必须保留 CODING
        RequestProfile strongCoding = simpleProfile("排查并发死锁与状态机正确性", 100L, false, 0, 70, 0, false);
        when(embeddingPort.embed(anyString(), anyLong()))
                .thenReturn(EmbeddingOutcome.ok(new float[]{0F, 0F, 0F, 1F}, false, 4L));

        ComplexityAssessment out = classifier.classify(strongCoding, 0.65D, ClassificationInvocationMode.LIVE);

        assertEquals(ClassificationSource.SEMANTIC_HYBRID, out.source());
        assertEquals(ComplexityTier.L4_REASONING, out.tier());
        assertEquals(TaskDomain.CODING, out.domain(), "强代码信号（codeSignalScore >= 60）不得被语义领域覆写");
    }

    @Test
    void sameTierSemanticAgreementBoostsConfidenceAndSuppressesConservativeEscalation() {
        properties.getClassifier().setMode(ClassifierMode.HYBRID);
        // 构造落在 L2 上界边缘区间的请求：tokens=2500(+22), turns=6(+12), sys=1600(+8), tools=1(+8) => rawScore=50
        // 纯规则 baseTier=L2_MODERATE、baseConfidence=0.58 < 0.65 -> 保守升档为 L3_COMPLEX；
        // structuralFloor=L2_MODERATE；当语义高置信一致判为 L2_MODERATE 时，置信度拉高至 >= 0.65，抑制无谓升档。
        RequestProfile boundaryL2 = new RequestProfile(
                ModelOperation.CHAT_COMPLETIONS, false,
                Set.of("model", "messages"), Set.of("role", "content"), Set.of("user"),
                RequestProfile.ToolChoiceKind.ABSENT,
                false, false, false, false, false, false, false, Set.of(),
                2_500L, null, 6, 1_600, 1, 0, 0, false,
                RequestProfile.ChatProtocolFacts.EMPTY, "写一个解析配置的单函数脚本");

        ComplexityAssessment heuristicOnly = heuristic.classify(boundaryL2, 0.65D);
        assertEquals(ComplexityTier.L3_COMPLEX, heuristicOnly.tier());
        assertTrue(heuristicOnly.escalated(), "纯规则基线应在边界低置信时触发保守升档");

        when(embeddingPort.embed(anyString(), anyLong()))
                .thenReturn(EmbeddingOutcome.ok(new float[]{0F, 1F, 0F, 0F}, false, 3L));

        ComplexityAssessment hybridOut = classifier.classify(boundaryL2, 0.65D, ClassificationInvocationMode.LIVE);

        assertEquals(ClassificationSource.SEMANTIC_HYBRID, hybridOut.source());
        assertEquals(ComplexityTier.L2_MODERATE, hybridOut.tier(), "语义同档高置信一致应抑制无谓保守升档");
        assertFalse(hybridOut.escalated());
        assertTrue(hybridOut.confidence() >= 0.65D);
    }

    @Test
    void pinnedFastPathShortCircuitsOnnxEvenInHybridMode() {
        properties.getClassifier().setMode(ClassifierMode.HYBRID);
        RequestProfile profile = simpleProfile("请严格证明费马大定理", 100L, false, 0, 0, 0, false);

        ComplexityAssessment out = classifier.classify(
                profile, 0.65D, ClassificationInvocationMode.PINNED_FAST_PATH);

        assertEquals(ClassificationSource.HEURISTIC, out.source());
        verify(embeddingPort, never()).embed(anyString(), anyLong());
    }

    private static RequestProfile simpleProfile(String semanticText, long tokens, boolean multimodal,
                                                int tools, int codeScore, int reasoningScore,
                                                boolean explicitReasoning) {
        return new RequestProfile(
                ModelOperation.CHAT_COMPLETIONS, false,
                Set.of("model", "messages"), Set.of("role", "content"), Set.of("user"),
                RequestProfile.ToolChoiceKind.ABSENT,
                multimodal, false, false, false, false, false, false, Set.of(),
                tokens, null, 1, 0, tools, codeScore, reasoningScore, explicitReasoning,
                RequestProfile.ChatProtocolFacts.EMPTY, semanticText);
    }
}
