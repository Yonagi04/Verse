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

    @Test
    void contextWindowConstraintDoesNotOverflowOnMaxLongTokens() {
        TenantPlanEntitlement standard = TenantPlanPolicy.resolve("TEAM", TenantPlanTier.STANDARD);
        RequestProfile hugeMaxTokens = extractor.extract(
                "{\"model\":\"auto\",\"max_tokens\":9223372036854775807,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment assessment = new ComplexityAssessment(
                ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.90D, false);

        // 候选未配置 maxOutputTokens 但配置了 contextWindow -> 绝不能因有符号 long 溢出绕过检查
        RouteCandidateDescriptor unconfiguredMaxOut = candidate(11L, "no-max-out",
                UpstreamProtocol.OPENAI_COMPAT, 128_000L, null, Set.of(), true);
        HardConstraintFilter.FilterOutcome outcome = filter.filter(
                List.of(unconfiguredMaxOut), Map.of(), hugeMaxTokens, assessment, standard, 0.92D);
        assertTrue(outcome.qualified().isEmpty());
        assertTrue(outcome.rejected().stream()
                .anyMatch(r -> r.serviceId().equals(11L) && "CONTEXT_WINDOW_INSUFFICIENT".equals(r.reason())));
    }

    @Test
    void protocolCompatibilityMatchesNativeAdapterEdgePreconditionsOneToOne() {
        // 1. assistant 同时带 content="" 与 tool_calls（OpenAI SDK 常见形态）-> Anthropic 与 Gemini 均拒绝，OpenAI 放行
        RequestProfile emptyContentWithToolCalls = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"assistant\",\"content\":\"\","
                        + "\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"f\",\"arguments\":\"{}\"}}]}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OPENAI_COMPAT, null, emptyContentWithToolCalls));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, emptyContentWithToolCalls));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, emptyContentWithToolCalls));

        // 2. assistant 带 content=null + 非空 tool_calls -> Anthropic/Gemini/Bedrock 放行
        RequestProfile nullContentWithToolCalls = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"assistant\",\"content\":null,"
                        + "\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"f\",\"arguments\":\"{}\"}}]}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, nullContentWithToolCalls));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, nullContentWithToolCalls));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", nullContentWithToolCalls));

        // 3. 非工具消息 content 为 null 或缺省 -> 四大原生适配器全拒
        RequestProfile missingContentUser = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, missingContentUser));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, missingContentUser));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", missingContentUser));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OLLAMA_NATIVE, null, missingContentUser));

        // 4. tool_choice 大小写/空格与显式 null -> Anthropic 与 Bedrock 均严格拒绝
        RequestProfile upperToolChoice = extractor.extract(
                "{\"model\":\"auto\",\"tool_choice\":\"AUTO\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, upperToolChoice));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", upperToolChoice));

        RequestProfile nullToolChoice = extractor.extract(
                "{\"model\":\"auto\",\"tool_choice\":null,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, nullToolChoice));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", nullToolChoice));

        // 5. 按角色字段校验：user 带 tool_calls、assistant 带 tool_call_id、system 带 tool_calls
        RequestProfile userWithToolCalls = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\",\"tool_calls\":[]}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, userWithToolCalls));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, userWithToolCalls));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", userWithToolCalls));

        RequestProfile assistantWithToolCallId = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"assistant\",\"content\":\"hi\",\"tool_call_id\":\"c1\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, assistantWithToolCallId));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, assistantWithToolCallId));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", assistantWithToolCallId));

        // 6. tools 非 function 类型 & Bedrock 空 messages[] & parameters 非对象
        RequestProfile nonFunctionTool = extractor.extract(
                "{\"model\":\"auto\",\"tools\":[{\"type\":\"web_search\"}],\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OPENAI_COMPAT, null, nonFunctionTool));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, nonFunctionTool));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, nonFunctionTool));
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", nonFunctionTool));

        RequestProfile emptyMessages = extractor.extract(
                "{\"model\":\"auto\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", emptyMessages));

        RequestProfile nonObjectToolParams = extractor.extract(
                "{\"model\":\"auto\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"f\",\"parameters\":\"bad\"}}],"
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNotNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", nonObjectToolParams));
    }

    @Test
    void customRouteGroupFilterBypassesParticipateInAutoFlagWhileDefaultAutoEnforcesIt() {
        TenantPlanEntitlement standard = TenantPlanPolicy.resolve("TEAM", TenantPlanTier.STANDARD);
        RequestProfile req = extractor.extract(
                "{\"model\":\"auto:coding\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment assessment = new ComplexityAssessment(ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.90D, false);
        RouteCandidateDescriptor optedOutFlagship = candidate(99L, "claude-opus",
                UpstreamProtocol.OPENAI_COMPAT, 200_000L, 8192L, Set.of(), false);

        // 默认 auto 组（checkParticipateInAuto = true）淘汰 OPTED_OUT_OF_AUTO
        HardConstraintFilter.FilterOutcome defaultOutcome = filter.filter(
                List.of(optedOutFlagship), Map.of(), req, assessment, standard, 0.92D, true, true);
        assertTrue(defaultOutcome.qualified().isEmpty());
        assertTrue(defaultOutcome.rejected().stream()
                .anyMatch(r -> r.serviceId().equals(99L) && "OPTED_OUT_OF_AUTO".equals(r.reason())));

        // 自定义命名路由组（checkParticipateInAuto = false）放行显式成员，不受全局 participate_in_auto=0 限制
        HardConstraintFilter.FilterOutcome customOutcome = filter.filter(
                List.of(optedOutFlagship), Map.of(), req, assessment, standard, 0.92D, true, false);
        assertEquals(1, customOutcome.qualified().size());
        assertEquals(99L, customOutcome.qualified().getFirst().serviceId());
    }

    @Test
    void nativeProtocolsAllowStrippablePromptCacheKeyWhileStillRejectingOtherUnknownFields() {
        RequestProfile withValidPck = extractor.extract(
                "{\"model\":\"auto\",\"prompt_cache_key\":\"session-alpha\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OPENAI_COMPAT, null, withValidPck));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, withValidPck));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, withValidPck));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", withValidPck));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OLLAMA_NATIVE, null, withValidPck));

        // 即使携带非法类型的 prompt_cache_key（智能路由转发前将无条件剥离），也不误淘汰原生候选
        RequestProfile withInvalidPck = extractor.extract(
                "{\"model\":\"auto\",\"prompt_cache_key\":999,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, withInvalidPck));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, withInvalidPck));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(
                UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", withInvalidPck));
        assertNull(ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OLLAMA_NATIVE, null, withInvalidPck));

        // 同时携带其他不受支持顶层字段时仍严格拒绝
        RequestProfile withExtraUnknown = extractor.extract(
                "{\"model\":\"auto\",\"prompt_cache_key\":\"s1\",\"presence_penalty\":0.5,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertEquals("ANTHROPIC_UNSUPPORTED_FIELDS",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.ANTHROPIC_MESSAGES, null, withExtraUnknown));
        assertEquals("GEMINI_UNSUPPORTED_FIELDS",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.GEMINI_GENERATE_CONTENT, null, withExtraUnknown));
        assertEquals("BEDROCK_UNSUPPORTED_FIELDS",
                ProtocolFeatureCompatibility.incompatibilityReason(
                        UpstreamProtocol.BEDROCK_CONVERSE, "{\"region\":\"us-east-1\"}", withExtraUnknown));
        assertEquals("OLLAMA_UNSUPPORTED_FIELDS",
                ProtocolFeatureCompatibility.incompatibilityReason(UpstreamProtocol.OLLAMA_NATIVE, null, withExtraUnknown));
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
