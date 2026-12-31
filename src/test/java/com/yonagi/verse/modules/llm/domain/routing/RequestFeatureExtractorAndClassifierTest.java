package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestFeatureExtractorAndClassifierTest {

    private final RequestFeatureExtractor extractor = new RequestFeatureExtractor();
    private final HeuristicComplexityClassifier classifier = new HeuristicComplexityClassifier();

    @Test
    void extractsSimpleChatRequestAsL1General() {
        String body = """
                {
                  "model": "auto",
                  "messages": [{"role": "user", "content": "把这句话翻译成英文：今天天气很好"}]
                }
                """;
        RequestProfile profile = extractor.extract(body, ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment assessment = classifier.classify(profile);

        assertEquals(ModelOperation.CHAT_COMPLETIONS, profile.operation());
        assertFalse(profile.stream());
        assertTrue(profile.requiredTags().isEmpty());
        assertEquals(1, profile.turnCount());
        assertEquals(ComplexityTier.L1_SIMPLE, assessment.tier());
        assertEquals(TaskDomain.GENERAL, assessment.domain());
    }

    @Test
    void extractsCodingAndToolCallingChatRequestAsL3Coding() {
        String body = """
                {
                  "model": "auto",
                  "stream": true,
                  "max_completion_tokens": 4096,
                  "tools": [
                    {"type": "function", "function": {"name": "read_file", "parameters": {"type": "object"}}},
                    {"type": "function", "function": {"name": "run_test", "parameters": {"type": "object"}}},
                    {"type": "function", "function": {"name": "git_diff", "parameters": {"type": "object"}}}
                  ],
                  "tool_choice": "auto",
                  "response_format": {"type": "json_object"},
                  "messages": [
                    {"role": "system", "content": "你是一名资深 Java 架构师，擅长排查并发死锁与性能瓶颈。"},
                    {"role": "user", "content": "请帮我重构下面的 Java 代码并修复 NullPointerException：\\n```java\\npublic class Foo {}\\n```"}
                  ]
                }
                """;
        RequestProfile profile = extractor.extract(body, ModelOperation.CHAT_COMPLETIONS);
        ComplexityAssessment assessment = classifier.classify(profile);

        assertTrue(profile.stream());
        assertEquals(4096L, profile.requestedMaxOutputTokens());
        assertTrue(profile.requiredTags().contains(RequestFeatureExtractor.TAG_TOOL_CALLING));
        assertTrue(profile.requiredTags().contains(RequestFeatureExtractor.TAG_STRUCTURED_OUTPUT));
        assertEquals(RequestProfile.ToolChoiceKind.AUTO, profile.toolChoiceKind());
        assertEquals(TaskDomain.CODING, assessment.domain());
        assertTrue(assessment.tier().level() >= ComplexityTier.L3_COMPLEX.level());
    }

    @Test
    void extractsResponsesProtocolFeaturesIncludingReasoningAndMultimodal() {
        String body = """
                {
                  "model": "auto",
                  "instructions": "请逐步推导并给出严格数学证明。",
                  "input": [
                    {
                      "role": "user",
                      "content": [
                        {"type": "input_text", "text": "使用数学归纳法证明下列不等式 \\\\sum_{i=1}^n i = n(n+1)/2"},
                        {"type": "input_image", "image_url": "https://example.invalid/fig.png"}
                      ]
                    }
                  ],
                  "text": {"format": {"type": "json_schema", "name": "proof"}},
                  "reasoning": {"effort": "high"},
                  "max_output_tokens": 2048
                }
                """;
        RequestProfile profile = extractor.extract(body, ModelOperation.RESPONSES);
        ComplexityAssessment assessment = classifier.classify(profile);

        assertEquals(ModelOperation.RESPONSES, profile.operation());
        assertEquals(2048L, profile.requestedMaxOutputTokens());
        assertTrue(profile.hasMultimodalContent());
        assertTrue(profile.explicitReasoningEffort());
        assertTrue(profile.requiredTags().contains(RequestFeatureExtractor.TAG_IMAGE_UNDERSTANDING));
        assertTrue(profile.requiredTags().contains(RequestFeatureExtractor.TAG_STRUCTURED_OUTPUT));
        assertEquals(ComplexityTier.L4_REASONING, assessment.tier());
        assertEquals(TaskDomain.REASONING, assessment.domain());
    }

    @Test
    void rejectsNonPositiveMaxTokensAndMaxOutputTokensWithA000808() {
        ClientException badChat = assertThrows(ClientException.class,
                () -> extractor.validateAndExtractRequestedMaxOutput(
                        "{\"model\":\"auto\",\"max_tokens\":0,\"messages\":[]}",
                        ModelOperation.CHAT_COMPLETIONS));
        assertEquals(LlmForwardErrorCodeEnum.OUTPUT_TOKEN_LIMIT_INVALID.code(), badChat.getErrorCode());

        ClientException badResponses = assertThrows(ClientException.class,
                () -> extractor.validateAndExtractRequestedMaxOutput(
                        "{\"model\":\"auto\",\"max_output_tokens\":-10,\"input\":\"hi\"}",
                        ModelOperation.RESPONSES));
        assertEquals(LlmForwardErrorCodeEnum.OUTPUT_TOKEN_LIMIT_INVALID.code(), badResponses.getErrorCode());

        ClientException stringTokens = assertThrows(ClientException.class,
                () -> extractor.validateAndExtractRequestedMaxOutput(
                        "{\"model\":\"auto\",\"max_completion_tokens\":\"100\",\"messages\":[]}",
                        ModelOperation.CHAT_COMPLETIONS));
        assertEquals(LlmForwardErrorCodeEnum.OUTPUT_TOKEN_LIMIT_INVALID.code(), stringTokens.getErrorCode());
    }

    @Test
    void escalatesConservativelyWhenScoreFallsInLowConfidenceBoundaryZone() {
        // 构造落在 L1/L2 边界区间（score 约 20~30）的中等无强特征请求，验证低置信保守升档
        RequestProfile boundaryProfile = new RequestProfile(
                ModelOperation.CHAT_COMPLETIONS,
                false,
                java.util.Set.of("model", "messages"),
                java.util.Set.of("role", "content"),
                java.util.Set.of("user"),
                RequestProfile.ToolChoiceKind.ABSENT,
                false, false, false, false, false, false, false,
                java.util.Set.of(),
                500L, // +12
                null,
                3,    // +7
                450,  // +4 => score = 23 (within margin 5 of L1_UPPER=25)
                0,
                0,
                0,
                false,
                RequestProfile.ChatProtocolFacts.EMPTY);
        ComplexityAssessment assessment = classifier.classify(boundaryProfile);
        assertTrue(assessment.escalated());
        assertEquals(ComplexityTier.L2_MODERATE, assessment.tier());
        assertTrue(assessment.confidence() < 0.65D);
    }

    @Test
    void rejectsMalformedFieldTypesWithClientExceptionInsteadOfFastjsonException() {
        String[] malformedChatBodies = {
                "{\"model\":\"auto\",\"stream\":\"yes\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "{\"model\":\"auto\",\"messages\":\"hi\"}",
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"assistant\",\"tool_calls\":\"bad\"}]}",
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"assistant\",\"tool_calls\":[{\"type\":\"function\",\"function\":\"bad\"}]}]}",
                "{\"model\":\"auto\",\"tools\":\"none\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "{\"model\":\"auto\",\"tools\":[{\"type\":\"function\",\"function\":\"bad\"}],\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "{\"model\":\"auto\",\"response_format\":\"json_object\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"
        };
        for (String body : malformedChatBodies) {
            ClientException ex = assertThrows(ClientException.class,
                    () -> extractor.extract(body, ModelOperation.CHAT_COMPLETIONS),
                    "Malformed chat payload should raise 400 ClientException: " + body);
            assertEquals(LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID.code(), ex.getErrorCode());
        }

        String[] malformedResponsesBodies = {
                "{\"model\":\"auto\",\"reasoning\":true,\"input\":\"hi\"}",
                "{\"model\":\"auto\",\"text\":\"plain\",\"input\":\"hi\"}",
                "{\"model\":\"auto\",\"text\":{\"format\":\"json_object\"},\"input\":\"hi\"}",
                "{\"model\":\"auto\",\"tools\":{},\"input\":\"hi\"}"
        };
        for (String body : malformedResponsesBodies) {
            ClientException ex = assertThrows(ClientException.class,
                    () -> extractor.extract(body, ModelOperation.RESPONSES),
                    "Malformed responses payload should raise 400 ClientException: " + body);
            assertEquals(LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID.code(), ex.getErrorCode());
        }
    }

    @Test
    void handlesVeryLargeInputLinearlyWithoutReDoS() {
        String repeated = "普通中文业务文本内容 ".repeat(12_000);
        String body = "{\"model\":\"auto\",\"input\":\"" + repeated + "\"}";
        long startNanos = System.nanoTime();
        RequestProfile profile = extractor.extract(body, ModelOperation.RESPONSES);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(profile.estimatedInputTokens() > 20_000L);
        assertTrue(elapsedMs < 200L, "大文本特征提取应保持有界扫描低延迟，实际耗时=" + elapsedMs + "ms");
    }
}
