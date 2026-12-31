package com.yonagi.verse.modules.llm.infra.routing;

import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.EmbeddingOutcome;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.Status;
import com.yonagi.verse.modules.llm.domain.routing.TaskDomain;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties.ClassifierMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SemanticAnchorRegistryTest {

    @Test
    void enforcesTotalBootstrapTimeoutBudgetAndAbortsEarlyWithoutBlockingPerAnchor() {
        LlmRoutingProperties props = hybridProps(1_000L, "");
        SemanticEmbeddingPort port = mock(SemanticEmbeddingPort.class);
        when(port.isReady()).thenReturn(true);

        AtomicLong fakeClockNanos = new AtomicLong(0L);
        List<Long> observedTimeouts = new ArrayList<>();
        when(port.embedForBootstrap(anyString(), anyLong())).thenAnswer(inv -> {
            long timeoutMs = inv.getArgument(1);
            observedTimeouts.add(timeoutMs);
            // 模拟每次预编码耗时 400ms：总预算 1000ms 下最多执行 3 次（剩余 1000 -> 600 -> 200 -> 耗尽中止）
            fakeClockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(400L));
            return EmbeddingOutcome.ok(new float[]{1.0F, 0.0F}, false, 400L);
        });

        SemanticAnchorRegistry registry = new SemanticAnchorRegistry(props, port);
        registry.initialize(fakeClockNanos::get);

        assertFalse(registry.isReady(), "总预算耗尽导致提前中止时必须 fail-closed 降级");
        assertTrue(registry.anchors().isEmpty());
        assertEquals(3, observedTimeouts.size(), "必须按总预算提前中止，绝不可对 120 条逐条重试");
        assertEquals(List.of(1_000L, 600L, 200L), observedTimeouts, "每次调用应传入递减的剩余总预算");
    }

    @Test
    void abortsImmediatelyOnEngineUnavailableOrConsecutiveFailures() {
        // 1) 引擎返回 UNAVAILABLE：第 1 次调用后立刻中止
        LlmRoutingProperties props = hybridProps(5_000L, "");
        SemanticEmbeddingPort unavailablePort = mock(SemanticEmbeddingPort.class);
        when(unavailablePort.isReady()).thenReturn(true);
        AtomicInteger unavailableCalls = new AtomicInteger();
        when(unavailablePort.embedForBootstrap(anyString(), anyLong())).thenAnswer(inv -> {
            unavailableCalls.incrementAndGet();
            return EmbeddingOutcome.failed(Status.UNAVAILABLE, 1L);
        });

        SemanticAnchorRegistry reg1 = new SemanticAnchorRegistry(props, unavailablePort);
        reg1.initialize(System::nanoTime);
        assertFalse(reg1.isReady());
        assertEquals(1, unavailableCalls.get(), "遇 UNAVAILABLE 必须立即中止循环");

        // 2) 连续 3 次 ERROR：第 3 次失败后立刻中止
        SemanticEmbeddingPort errorPort = mock(SemanticEmbeddingPort.class);
        when(errorPort.isReady()).thenReturn(true);
        AtomicInteger errorCalls = new AtomicInteger();
        when(errorPort.embedForBootstrap(anyString(), anyLong())).thenAnswer(inv -> {
            errorCalls.incrementAndGet();
            return EmbeddingOutcome.failed(Status.ERROR, 2L);
        });

        SemanticAnchorRegistry reg2 = new SemanticAnchorRegistry(props, errorPort);
        reg2.initialize(System::nanoTime);
        assertFalse(reg2.isReady());
        assertEquals(3, errorCalls.get(), "遇连续失败达到阈值必须立即中止循环");
    }

    @Test
    void builtinAnchorsFailClosedWhenAnyAnchorFailsAndSucceedWhenAllEncoded() {
        LlmRoutingProperties props = hybridProps(5_000L, "");

        // 1) 内置 120 条中有 1 条失败（其余 119 条仍覆盖全部 4 档）：要求 fail-closed
        SemanticEmbeddingPort partialPort = mock(SemanticEmbeddingPort.class);
        when(partialPort.isReady()).thenReturn(true);
        AtomicInteger seq = new AtomicInteger();
        when(partialPort.embedForBootstrap(anyString(), anyLong())).thenAnswer(inv -> {
            if (seq.incrementAndGet() == 10) {
                return EmbeddingOutcome.failed(Status.ERROR, 1L);
            }
            return EmbeddingOutcome.ok(new float[]{1.0F, 0.0F, 0.0F, 0.0F}, false, 1L);
        });
        SemanticAnchorRegistry partialRegistry = new SemanticAnchorRegistry(props, partialPort);
        partialRegistry.initialize(System::nanoTime);
        assertFalse(partialRegistry.isReady(), "内置锚点出现任意失败都必须 fail-closed");
        assertTrue(partialRegistry.anchors().isEmpty());

        // 2) 内置 120 条全部成功：就绪并加载完整 120 条
        SemanticEmbeddingPort healthyPort = mock(SemanticEmbeddingPort.class);
        when(healthyPort.isReady()).thenReturn(true);
        when(healthyPort.embedForBootstrap(anyString(), anyLong()))
                .thenReturn(EmbeddingOutcome.ok(new float[]{1.0F, 0.0F, 0.0F, 0.0F}, false, 1L));
        SemanticAnchorRegistry healthyRegistry = new SemanticAnchorRegistry(props, healthyPort);
        healthyRegistry.initialize(System::nanoTime);
        assertTrue(healthyRegistry.isReady());
        assertEquals(120, healthyRegistry.anchors().size());
    }

    @Test
    void externalAnchorsRequireAllFourComplexityTiers(@TempDir Path tempDir) throws IOException {
        Path missingTiersFile = tempDir.resolve("missing-tiers.yml");
        Files.writeString(missingTiersFile, """
                anchors:
                  - id: ext-l1
                    category: 闲聊
                    tier: L1_SIMPLE
                    domain: GENERAL
                    text: 你好
                  - id: ext-l2
                    category: 脚本
                    tier: L2_MODERATE
                    domain: CODING
                    text: 写个排序函数
                """, StandardCharsets.UTF_8);

        SemanticEmbeddingPort port = mock(SemanticEmbeddingPort.class);
        when(port.isReady()).thenReturn(true);
        when(port.embedForBootstrap(anyString(), anyLong()))
                .thenReturn(EmbeddingOutcome.ok(new float[]{1.0F, 0.0F}, false, 1L));

        SemanticAnchorRegistry incompleteReg = new SemanticAnchorRegistry(
                hybridProps(5_000L, missingTiersFile.toString()), port);
        incompleteReg.initialize(System::nanoTime);
        assertFalse(incompleteReg.isReady(), "外部锚点缺少 L3/L4 档位时必须 fail-closed");
        assertTrue(incompleteReg.anchors().isEmpty());

        Path completeFile = tempDir.resolve("complete-tiers.yml");
        Files.writeString(completeFile, """
                anchors:
                  - id: ext-l1
                    category: 闲聊
                    tier: L1_SIMPLE
                    domain: GENERAL
                    text: 你好
                  - id: ext-l2
                    category: 脚本
                    tier: L2_MODERATE
                    domain: CODING
                    text: 写个排序函数
                  - id: ext-l3
                    category: 架构
                    tier: L3_COMPLEX
                    domain: CODING
                    text: 设计分布式事务方案
                  - id: ext-l4
                    category: 证明
                    tier: L4_REASONING
                    domain: REASONING
                    text: 证明费马小定理
                """, StandardCharsets.UTF_8);

        SemanticAnchorRegistry completeReg = new SemanticAnchorRegistry(
                hybridProps(5_000L, completeFile.toString()), port);
        completeReg.initialize(System::nanoTime);
        assertTrue(completeReg.isReady());
        assertEquals(4, completeReg.anchors().size());
    }

    @Test
    void parseYamlStreamFiltersMalformedRowsNormalizesWeightsAndCapsAt512() {
        String yaml = """
                anchors:
                  - "not-a-map"
                  - id: missing-text
                    tier: L1_SIMPLE
                    domain: GENERAL
                  - id: bad-tier
                    tier: L9_UNKNOWN
                    domain: GENERAL
                    text: 无效档位
                  - id: bad-domain
                    tier: L1_SIMPLE
                    domain: UNKNOWN
                    text: 无效领域
                  - id: valid-neg-weight
                    category: 问答
                    tier: l1_simple
                    domain: general
                    weight: -3.5
                    text: 负权重应回退默认 1.0
                  - id: valid-str-weight
                    tier: L3_COMPLEX
                    domain: CODING
                    weight: "2.5"
                    text: 合法字符串权重且缺 category 应回退 tier 名
                  - id: valid-bad-str-weight
                    category: 推理
                    tier: L4_REASONING
                    domain: REASONING
                    weight: "not-a-number"
                    text: 非数字权重应回退 1.0
                """;
        List<SemanticAnchorRegistry.RawAnchor> parsed = SemanticAnchorRegistry.parseYamlStream(
                new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

        assertEquals(3, parsed.size());
        assertEquals("valid-neg-weight", parsed.get(0).id());
        assertEquals(1.0D, parsed.get(0).weight(), 1.0E-9D);
        assertEquals(ComplexityTier.L1_SIMPLE, parsed.get(0).tier());
        assertEquals(TaskDomain.GENERAL, parsed.get(0).domain());

        assertEquals("valid-str-weight", parsed.get(1).id());
        assertEquals(2.5D, parsed.get(1).weight(), 1.0E-9D);
        assertEquals("L3_COMPLEX", parsed.get(1).category());

        assertEquals("valid-bad-str-weight", parsed.get(2).id());
        assertEquals(1.0D, parsed.get(2).weight(), 1.0E-9D);

        // 非 Map 根与缺少 anchors 键应安全返回空列表
        assertTrue(SemanticAnchorRegistry.parseYamlStream(
                new ByteArrayInputStream("- just-a-list\n".getBytes(StandardCharsets.UTF_8))).isEmpty());
        assertTrue(SemanticAnchorRegistry.parseYamlStream(
                new ByteArrayInputStream("other: []\n".getBytes(StandardCharsets.UTF_8))).isEmpty());

        // 超过 512 条上限时截断为 512 条
        StringBuilder overLimit = new StringBuilder("anchors:\n");
        for (int i = 0; i < 550; i++) {
            overLimit.append("  - id: a-").append(i)
                    .append("\n    tier: L1_SIMPLE\n    domain: GENERAL\n    text: item-").append(i).append('\n');
        }
        List<SemanticAnchorRegistry.RawAnchor> capped = SemanticAnchorRegistry.parseYamlStream(
                new ByteArrayInputStream(overLimit.toString().getBytes(StandardCharsets.UTF_8)));
        assertEquals(512, capped.size());
    }

    @Test
    void builtinAnchorCatalogContainsBalancedValidEntriesAcrossAllFourTiers() throws IOException {
        ClassPathResource builtin = new ClassPathResource("llm-routing-anchors.yml");
        assertTrue(builtin.exists(), "内置 llm-routing-anchors.yml 必须存在于 classpath");
        List<SemanticAnchorRegistry.RawAnchor> anchors;
        try (InputStream in = builtin.getInputStream()) {
            anchors = SemanticAnchorRegistry.parseYamlStream(in);
        }
        assertEquals(120, anchors.size());
        Map<ComplexityTier, Integer> counts = new EnumMap<>(ComplexityTier.class);
        for (SemanticAnchorRegistry.RawAnchor anchor : anchors) {
            assertFalse(anchor.id().isBlank());
            assertFalse(anchor.category().isBlank());
            assertFalse(anchor.text().isBlank());
            assertTrue(Double.isFinite(anchor.weight()) && anchor.weight() > 0.0D);
            counts.merge(anchor.tier(), 1, Integer::sum);
        }
        for (ComplexityTier tier : ComplexityTier.values()) {
            assertEquals(30, counts.getOrDefault(tier, 0), "每个复杂度档位应均衡包含 30 条内置锚点: " + tier);
        }
    }

    private static LlmRoutingProperties hybridProps(long bootstrapTimeoutMs, String anchorsPath) {
        LlmRoutingProperties props = new LlmRoutingProperties();
        props.getClassifier().setMode(ClassifierMode.HYBRID);
        props.getClassifier().setBootstrapTimeoutMs(bootstrapTimeoutMs);
        props.getClassifier().setAnchorsPath(anchorsPath);
        return props;
    }
}
