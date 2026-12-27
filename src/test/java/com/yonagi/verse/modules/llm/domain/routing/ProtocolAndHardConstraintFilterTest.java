package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProtocolAndHardConstraintFilterTest {

    private final RequestFeatureExtractor extractor = new RequestFeatureExtractor();
    private final HardConstraintFilter filter = new HardConstraintFilter();

    @Test
    void protocolCompatibilityMatchesNativeAdapterStrictWhitelists() {
        RequestProfile withStreamOptions = extractor.extract(
                "{\"model\":\"auto\",\"stream\":true,\"stream_options\":{\"include_usage\":true},"
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.OPENAI_COMPAT, null, withStreamOptions));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.AZURE_OPENAI_V1, null, withStreamOptions));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.ANTHROPIC_MESSAGES, null, withStreamOptions));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, withStreamOptions));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", withStreamOptions));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.OLLAMA_NATIVE, null, withStreamOptions));

        RequestProfile specificToolChoice = extractor.extract(
                "{\"model\":\"auto\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"f\",\"parameters\":{}}}],"
                        + "\"tool_choice\":{\"type\":\"function\",\"function\":{\"name\":\"f\"}},"
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.OPENAI_COMPAT, null, specificToolChoice));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.ANTHROPIC_MESSAGES, null, specificToolChoice));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, specificToolChoice));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", specificToolChoice));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.OLLAMA_NATIVE, null, specificToolChoice));

        RequestProfile simpleChat = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.BEDROCK_CONVERSE, "{}", simpleChat));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-west-2\"}", simpleChat));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.AZURE_OPENAI_DEPLOYMENT, "{\"deployment\":\"gpt\"}", simpleChat));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.AZURE_OPENAI_DEPLOYMENT,
                "{\"deployment\":\"gpt\",\"apiVersion\":\"2024-10-21\"}", simpleChat));

        RequestProfile responses = extractor.extract(
                "{\"model\":\"auto\",\"input\":\"hello\"}",
                ModelOperation.RESPONSES);
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.OPENAI_COMPAT, null, responses));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.AZURE_OPENAI_V1, null, responses));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.ANTHROPIC_MESSAGES, null, responses));
    }

    @Test
    void hardFilterSeparatesStaticIncompatibilityFromRuntimeDegradation() {
        TenantPlanEntitlement premium = TenantPlanPolicy.resolve("TEAM", TenantPlanTier.PREMIUM);
        TenantPlanEntitlement standard = TenantPlanPolicy.resolve("TEAM", TenantPlanTier.STANDARD);
        RequestProfile profile = extractor.extract(
                "{\"model\":\"auto\",\"max_tokens\":2000,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment assessment = new ComplexityAssessment(
                ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.90D, false);

        RouteCandidateDescriptor healthy = candidate(1L, "gpt-ok", UpstreamProtocol.OPENAI_COMPAT,
                128_000L, 4096L, Set.of(), true);
        RouteCandidateDescriptor optedOut = candidate(2L, "gpt-optout", UpstreamProtocol.OPENAI_COMPAT,
                128_000L, 4096L, Set.of(), false);
        RouteCandidateDescriptor smallOut = candidate(3L, "gpt-small-out", UpstreamProtocol.OPENAI_COMPAT,
                128_000L, 1000L, Set.of(), true);
        RouteCandidateDescriptor smallCtx = candidate(4L, "gpt-small-ctx", UpstreamProtocol.OPENAI_COMPAT,
                1000L, 4096L, Set.of(), true);
        RouteCandidateDescriptor bedrock = candidate(5L, "bedrock-model", UpstreamProtocol.BEDROCK_CONVERSE,
                128_000L, 4096L, Set.of(), true);
        RouteCandidateDescriptor circuitOpen = candidate(6L, "gpt-cb", UpstreamProtocol.OPENAI_COMPAT,
                128_000L, 4096L, Set.of(), true);
        RouteCandidateDescriptor budgetFull = candidate(7L, "gpt-budget", UpstreamProtocol.OPENAI_COMPAT,
                128_000L, 4096L, Set.of(), true);

        Map<Long, CandidateRuntimeSnapshot> runtime = Map.of(
                6L, new CandidateRuntimeSnapshot(6L, true, 0L, 0D, 0D, 0L, 1D, 1D, 1D, false, false, null),
                7L, new CandidateRuntimeSnapshot(7L, false, 0L, 0D, 0D, 0L, 1D, 1D, 1D, false, true, null)
        );

        HardConstraintFilter.FilterOutcome stdOutcome = filter.filter(
                List.of(healthy, optedOut, smallOut, smallCtx, bedrock, circuitOpen, budgetFull),
                runtime, profile, assessment, standard, 0.92D);

        assertEquals(1, stdOutcome.qualified().size());
        assertEquals(1L, stdOutcome.qualified().getFirst().serviceId());
        assertEquals(2, stdOutcome.runtimeDegraded().size());
        assertTrue(stdOutcome.rejected().stream()
                .anyMatch(r -> r.serviceId().equals(2L) && "OPTED_OUT_OF_AUTO".equals(r.reason()) && !r.runtimeOnly()));
        assertTrue(stdOutcome.rejected().stream()
                .anyMatch(r -> r.serviceId().equals(3L) && "MAX_OUTPUT_TOKENS_EXCEEDED".equals(r.reason()) && !r.runtimeOnly()));
        assertTrue(stdOutcome.rejected().stream()
                .anyMatch(r -> r.serviceId().equals(4L) && "CONTEXT_WINDOW_INSUFFICIENT".equals(r.reason()) && !r.runtimeOnly()));
        assertTrue(stdOutcome.rejected().stream()
                .anyMatch(r -> r.serviceId().equals(5L) && "PLAN_PROTOCOL_DISALLOWED".equals(r.reason()) && !r.runtimeOnly()));
        assertTrue(stdOutcome.rejected().stream()
                .anyMatch(r -> r.serviceId().equals(6L) && "CIRCUIT_BREAKER_OPEN".equals(r.reason()) && r.runtimeOnly()));
        assertTrue(stdOutcome.rejected().stream()
                .anyMatch(r -> r.serviceId().equals(7L) && "MODEL_BUDGET_UNAVAILABLE_OR_EXHAUSTED".equals(r.reason()) && r.runtimeOnly()));

        // PREMIUM 允许 Bedrock Converse，校验通过
        HardConstraintFilter.FilterOutcome premOutcome = filter.filter(
                List.of(bedrock), Map.of(), profile, assessment, premium, 0.92D);
        assertEquals(1, premOutcome.qualified().size());
        assertFalse(premOutcome.rejected().stream().anyMatch(r -> r.serviceId().equals(5L)));
    }

    @Test
    void nativeProtocolsRejectUnsupportedMessageShapesToolSchemasAndMultimodal() {
        // 多模态消息被 Anthropic/Gemini/Bedrock/Ollama 全部拒绝，但 OpenAI 兼容放行
        RequestProfile multimodal = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":["
                        + "{\"type\":\"text\",\"text\":\"describe\"},"
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"https://x/a.png\"}}]}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OPENAI_COMPAT, null, multimodal));
        assertEquals("ANTHROPIC_MULTIMODAL_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, multimodal));
        assertEquals("GEMINI_MULTIMODAL_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, multimodal));
        assertEquals("BEDROCK_MULTIMODAL_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", multimodal));
        assertEquals("OLLAMA_TOOLS_OR_MULTIMODAL_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OLLAMA_NATIVE, null, multimodal));

        // 带非法 message 键（如 name）被原生适配器拒绝
        RequestProfile withNameKey = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"name\":\"alice\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertEquals("ANTHROPIC_MESSAGE_SHAPE_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, withNameKey));
        assertEquals("GEMINI_MESSAGE_SHAPE_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, withNameKey));
        assertEquals("BEDROCK_MESSAGE_SHAPE_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", withNameKey));
        assertEquals("OLLAMA_MESSAGE_SHAPE_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OLLAMA_NATIVE, null, withNameKey));

        // Gemini 拒绝空 content 与不匹配的 tool_call_id；Bedrock 拒绝缺少 parameters 的工具定义与 tool_choice=required
        RequestProfile emptyContent = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertEquals("GEMINI_EMPTY_CONTENT_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, emptyContent));

        RequestProfile unmatchedTool = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"tool\",\"tool_call_id\":\"missing\",\"content\":\"ok\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertEquals("GEMINI_TOOL_HISTORY_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, unmatchedTool));

        RequestProfile missingParamsTool = extractor.extract(
                "{\"model\":\"auto\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"f\"}}],"
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertEquals("BEDROCK_TOOL_SCHEMA_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", missingParamsTool));

        RequestProfile requiredToolChoice = extractor.extract(
                "{\"model\":\"auto\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"f\",\"parameters\":{}}}],"
                        + "\"tool_choice\":\"required\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertEquals("BEDROCK_TOOL_CHOICE_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", requiredToolChoice));
        assertEquals("GEMINI_UNSUPPORTED_FIELDS",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, requiredToolChoice));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, requiredToolChoice));
        assertEquals("CHAT_PROTOCOL_UNSUPPORTED",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OPENROUTER_RERANK, null, requiredToolChoice));
    }

    private RouteCandidateDescriptor candidate(Long id, String name, UpstreamProtocol protocol,
                                               Long ctxWin, Long maxOut, Set<String> tags, boolean participate) {
        String settings = protocol == UpstreamProtocol.BEDROCK_CONVERSE ? "{\"region\":\"us-east-1\"}" : null;
        return new RouteCandidateDescriptor(
                id, name, "openai", "gpt-4o", settings, ctxWin, maxOut, null, null,
                Map.of(ModelOperation.CHAT_COMPLETIONS, protocol), tags, participate,
                null, null, null, null, 0);
    }
}
