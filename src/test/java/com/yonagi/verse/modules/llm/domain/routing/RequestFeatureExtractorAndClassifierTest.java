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
        // 先预热 Fastjson2 静态类加载，确保计时衡量的是实际特征提取与清洗耗时而非首次类初始化。
        extractor.extract("{\"model\":\"auto\",\"input\":\"warmup\"}", ModelOperation.RESPONSES);
        String repeated = "普通中文业务文本内容 ".repeat(12_000);
        String body = "{\"model\":\"auto\",\"input\":\"" + repeated + "\"}";
        long startNanos = System.nanoTime();
        RequestProfile profile = extractor.extract(body, ModelOperation.RESPONSES);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(profile.estimatedInputTokens() > 20_000L);
        assertTrue(elapsedMs < 200L, "大文本特征提取应保持有界扫描低延迟，实际耗时=" + elapsedMs + "ms");
    }

    @Test
    void classifierEscalationIsStrictlyMonotonicAndRespectsConfiguredThreshold() {
        // score=26..30（进入 L2 后紧邻下界 25）绝不应反向升档至 L3；而 score=50..55（紧邻 L2 上界 55）才保守升档 L3
        // 构造纯结构分值：tokens>=300(+12), turns>=6(+12), system>=400(+4) => score=28（L2 下界附近）
        RequestProfile score28 = new RequestProfile(
                ModelOperation.CHAT_COMPLETIONS, false,
                java.util.Set.of("model", "messages"), java.util.Set.of("role", "content"), java.util.Set.of("user"),
                RequestProfile.ToolChoiceKind.ABSENT,
                false, false, false, false, false, false, false, java.util.Set.of(),
                500L, null, 6, 450, 0, 0, 0, false, RequestProfile.ChatProtocolFacts.EMPTY);
        ComplexityAssessment assessment28 = classifier.classify(score28);
        assertEquals(28, assessment28.rawScore());
        assertEquals(ComplexityTier.L2_MODERATE, assessment28.tier());
        assertFalse(assessment28.escalated());

        // 构造 score=52（L2 上界下方边缘区间 [50..55]）：tokens>=8000(+30), turns>=6(+12), sys>=1500(+8), 4000+maxOut? -> 用 +20:
        // tokens>=2000(+22), turns>=6(+12), sys>=1500(+8), tool=1(+8) => 50
        RequestProfile score50 = new RequestProfile(
                ModelOperation.CHAT_COMPLETIONS, false,
                java.util.Set.of("model", "messages"), java.util.Set.of("role", "content"), java.util.Set.of("user"),
                RequestProfile.ToolChoiceKind.ABSENT,
                false, false, false, false, false, false, false, java.util.Set.of(),
                2500L, null, 6, 1600, 1, 0, 0, false, RequestProfile.ChatProtocolFacts.EMPTY);
        ComplexityAssessment escalated50 = classifier.classify(score50, 0.65D);
        assertEquals(50, escalated50.rawScore());
        assertEquals(ComplexityTier.L3_COMPLEX, escalated50.tier());
        assertTrue(escalated50.escalated());

        // 降低阈值到 0.50D（低于边界置信度 0.58D）时不再触发升档，验证配置真正生效
        ComplexityAssessment notEscalated50 = classifier.classify(score50, 0.50D);
        assertEquals(ComplexityTier.L2_MODERATE, notEscalated50.tier());
        assertFalse(notEscalated50.escalated());
    }

    @Test
    void longSystemPromptDoesNotStarveUserScanAndRegexesAvoidFalsePositives() {
        String longSystem = "这是一段非常冗长的系统提示词说明。".repeat(400); // > 6000 chars
        String body = "{\"model\":\"auto\",\"messages\":["
                + "{\"role\":\"system\",\"content\":\"" + longSystem + "\"},"
                + "{\"role\":\"user\",\"content\":\"请帮我排查 @Transactional 事务回滚和 NullPointerException 报错\"}"
                + "]}";
        RequestProfile profile = extractor.extract(body, ModelOperation.CHAT_COMPLETIONS);
        assertTrue(profile.codeSignalScore() >= 60, "长 System Prompt 不应饿死用户问题扫描且应正确识别 @Transactional");

        // 普通英文句子包含 select ... from 不应误报代码信号
        String plainEnglish = "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"Please select the best option from the list above.\"}]}";
        assertEquals(0, extractor.extract(plainEnglish, ModelOperation.CHAT_COMPLETIONS).codeSignalScore());

        // 真实 SQL 语句应命中代码信号
        String realSql = "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"Optimize: SELECT id, name FROM t_order WHERE status = 1\"}]}";
        assertTrue(extractor.extract(realSql, ModelOperation.CHAT_COMPLETIONS).codeSignalScore() > 0);

        // Chat 纯文本 JSONArray（LangChain/Vercel AI SDK 常见格式）不应标记为真实多模态，但保留 hasNonStringContent 供原生协议过滤
        String textPartsBody = "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"hello world\"}]}]}";
        RequestProfile textPartsProfile = extractor.extract(textPartsBody, ModelOperation.CHAT_COMPLETIONS);
        assertFalse(textPartsProfile.hasMultimodalContent());
        assertTrue(textPartsProfile.chatProtocolFacts().hasNonStringContent());

        // Responses function_call 历史条目的 arguments 计入估算输入 Token
        String largeArgs = "x".repeat(1200);
        String responsesWithFnCall = "{\"model\":\"auto\",\"input\":["
                + "{\"type\":\"function_call\",\"name\":\"search_docs\",\"arguments\":\"{\\\"q\\\":\\\"" + largeArgs + "\\\"}\"}"
                + "]}";
        RequestProfile fnCallProfile = extractor.extract(responsesWithFnCall, ModelOperation.RESPONSES);
        assertTrue(fnCallProfile.hasToolRoleHistory());
        assertTrue(fnCallProfile.estimatedInputTokens() >= 300L);
    }

    @Test
    void extractsCleanedSemanticTextAndRedactsPromptFromToString() {
        String secretPrompt = "MY_SUPER_SECRET_USER_QUERY_98765";
        String body = "{\"model\":\"auto\",\"messages\":["
                + "{\"role\":\"system\",\"content\":\"你是资深系统架构师，总是输出详尽的分布式证明\"},"
                + "{\"role\":\"user\",\"content\":\"" + secretPrompt
                + " ```java\\npublic class VeryLongCode { int x = 1; }\\n``` "
                + "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJ "
                + "https://example.com/very/long/path/with/many/segments/that/exceeds/forty/chars?token=abc\"}"
                + "]}";
        RequestProfile profile = extractor.extract(body, ModelOperation.CHAT_COMPLETIONS);

        assertTrue(profile.semanticText().contains(secretPrompt));
        assertTrue(profile.semanticText().contains("[代码片段]"));
        assertTrue(profile.semanticText().contains("[二进制附件]"));
        assertTrue(profile.semanticText().contains("[链接]"));
        assertFalse(profile.semanticText().contains("VeryLongCode"));
        assertFalse(profile.semanticText().contains("iVBORw0KGgo"));
        assertFalse(profile.semanticText().contains("资深系统架构师"), "存在用户提问时不应混入 System Prompt 污染语义");
        // INV-06：RequestProfile.toString() 严禁泄露原始 Prompt 文本
        assertFalse(profile.toString().contains(secretPrompt), "toString() 绝不可明文输出 semanticText");
        assertTrue(profile.toString().contains("semanticTextLength="));

        // 短追问（< 20 字符）自动前置拼接倒数第 2 轮用户提问
        String followUp = "{\"model\":\"auto\",\"messages\":["
                + "{\"role\":\"user\",\"content\":\"用 Java 写一个无锁环形队列并解决 ABA 问题\"},"
                + "{\"role\":\"assistant\",\"content\":\"好的...\"},"
                + "{\"role\":\"user\",\"content\":\"为什么？\"}"
                + "]}";
        RequestProfile followProfile = extractor.extract(followUp, ModelOperation.CHAT_COMPLETIONS);
        assertTrue(followProfile.semanticText().contains("无锁环形队列"));
        assertTrue(followProfile.semanticText().contains("为什么？"));
    }

    @Test
    void dataUriPrefixWithoutBase64RemainsStrictlyLinearAndRespectsValidHeaderWindow() {
        // 预热避免首次 JIT 编译影响计时
        RequestFeatureExtractor.cleanSemanticLinear("data:image/png;base64,AAAA", 2_000);

        String malicious = "data:".repeat(400) + "x".repeat(200_000);
        long startNanos = System.nanoTime();
        String cleaned = RequestFeatureExtractor.cleanSemanticLinear(malicious, 2_000);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertEquals(2_000, cleaned.length());
        assertFalse(cleaned.contains("[二进制附件]"), "不含 ;base64, 的 data: 不应被误替换");
        assertTrue(elapsedMs < 100L, "重复 data: 载荷必须保持 O(N) 线性时间，实际耗时=" + elapsedMs + "ms");

        // 合法空 MIME data URI 应正常脱敏，而 MIME 头含空白的伪造片段不应误触发
        assertEquals("[二进制附件] 结束",
                RequestFeatureExtractor.cleanSemanticLinear("data:;base64,AAAA 结束", 2_000));
        assertFalse(RequestFeatureExtractor.cleanSemanticLinear("data:image/png broken;base64,AAAA", 2_000)
                .contains("[二进制附件]"));
    }

    @Test
    void shortFollowUpAndLongSingleTurnPreserveTailCoreQuestionWithinBudget() {
        // 1) 短追问且上一轮超长（> 3000 字符）：必须完整保留最新追问，不得被 2000 字符头部截断丢弃
        String longPrevUser = "背景开头标记：" + "常规系统背景说明文字。".repeat(320) + "背景尾部关键线索。";
        String followUpBody = "{\"model\":\"auto\",\"messages\":["
                + "{\"role\":\"user\",\"content\":\"" + longPrevUser + "\"},"
                + "{\"role\":\"assistant\",\"content\":\"已了解。\"},"
                + "{\"role\":\"user\",\"content\":\"证明一下这个结论\"}"
                + "]}";
        RequestProfile followProfile = extractor.extract(followUpBody, ModelOperation.CHAT_COMPLETIONS);
        assertTrue(followProfile.semanticText().length() <= 2_000);
        assertTrue(followProfile.semanticText().startsWith("背景开头标记："));
        assertTrue(followProfile.semanticText().endsWith("证明一下这个结论"),
                "短追问最新提问必须保留在语义文本末尾");

        // 2) 单轮超长文档 + 跨代码围栏结尾核心提问：同时保留头部背景与真实结尾提问
        String longSingleTurn = "开头背景文档摘要：" + "这是一段冗长的接口文档说明内容。".repeat(220)
                + "\\n```java\\n" + "int line = 1;\\n".repeat(120) + "```\\n"
                + "请基于上述代码给出分布式锁无死锁的严格证明";
        String longBody = "{\"model\":\"auto\",\"messages\":["
                + "{\"role\":\"user\",\"content\":\"" + longSingleTurn + "\"}"
                + "]}";
        RequestProfile longProfile = extractor.extract(longBody, ModelOperation.CHAT_COMPLETIONS);
        assertTrue(longProfile.semanticText().length() <= 2_000);
        assertTrue(longProfile.semanticText().contains("开头背景文档摘要："), "应保留开头背景");
        assertTrue(longProfile.semanticText().contains("请基于上述代码给出分布式锁无死锁的严格证明"),
                "单轮超长文档结尾的核心提问必须保留在尾部窗口中");
    }

    @Test
    void splitsChatReusablePrefixAccuratelyForShortChatAndMultiRoundToolAgentLoops() {
        // 1) 2 轮短对话：可复用前缀远低于 1024 Token
        String shortChat = "{\"model\":\"auto\",\"messages\":["
                + "{\"role\":\"user\",\"content\":\"你好\"},"
                + "{\"role\":\"assistant\",\"content\":\"你好，有什么可以帮您？\"},"
                + "{\"role\":\"user\",\"content\":\"帮我把 apple 翻译成中文\"}"
                + "]}";
        RequestProfile shortProfile = extractor.extract(shortChat, ModelOperation.CHAT_COMPLETIONS);
        assertEquals(2, shortProfile.turnCount());
        assertTrue(shortProfile.reusablePrefixTokens() > 0L);
        assertTrue(shortProfile.reusablePrefixTokens() < 1024L);
        assertTrue(shortProfile.reusablePrefixTokens() < shortProfile.estimatedInputTokens());

        // 2) 20 轮单 user 工具调用 Agent 循环：turnCount 仍为 1，但末尾 assistant+tool 之前的前缀与 tools 全部计入可复用前缀
        StringBuilder messages = new StringBuilder();
        messages.append("{\"role\":\"system\",\"content\":\"").append("System prompt rules. ".repeat(40)).append("\"},");
        messages.append("{\"role\":\"user\",\"content\":\"Refactor the payment module.\"}");
        for (int round = 1; round <= 19; round++) {
            String callId = "call_" + round;
            messages.append(",{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"")
                    .append(callId).append("\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"src/File")
                    .append(round).append(".java\\\"}\"}}]}");
            messages.append(",{\"role\":\"tool\",\"tool_call_id\":\"").append(callId)
                    .append("\",\"content\":\"").append("public class FileContent { int x = 42; } ".repeat(12)).append("\"}");
        }
        // 最新一轮并行工具回调（assistant + 2 个连续 tool）均应划归本轮新增输入，不计入可复用前缀
        messages.append(",{\"role\":\"assistant\",\"content\":null,\"tool_calls\":["
                + "{\"id\":\"call_20a\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"A.java\\\"}\"}},"
                + "{\"id\":\"call_20b\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"B.java\\\"}\"}}]}");
        messages.append(",{\"role\":\"tool\",\"tool_call_id\":\"call_20a\",\"content\":\"").append("new_a ".repeat(400)).append("\"}");
        messages.append(",{\"role\":\"tool\",\"tool_call_id\":\"call_20b\",\"content\":\"").append("new_b ".repeat(400)).append("\"}");

        String agentBody = "{\"model\":\"auto\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"parameters\":{\"type\":\"object\"}}}],"
                + "\"messages\":[" + messages + "]}";
        RequestProfile agentProfile = extractor.extract(agentBody, ModelOperation.CHAT_COMPLETIONS);
        assertEquals(1, agentProfile.turnCount(), "单 user 多轮工具循环中 user 轮数保持为 1");
        assertTrue(agentProfile.reusablePrefixTokens() >= 2_000L, "历史工具回合与 tools 应计入可复用前缀");
        assertTrue(agentProfile.estimatedInputTokens() - agentProfile.reusablePrefixTokens() >= 1_000L,
                "最新一轮 assistant + 连续 tool 应归入新增输入");

        // 3) 含非对象元素混入 messages 时安全跳过，不引发下标越界或前缀错位
        String withBadElem = "{\"model\":\"auto\",\"messages\":[{\"role\":\"system\",\"content\":\""
                + "abc ".repeat(200) + "\"},\"corrupted\",{\"role\":\"user\",\"content\":\"hi\"}]}";
        RequestProfile badElemProfile = extractor.extract(withBadElem, ModelOperation.CHAT_COMPLETIONS);
        assertTrue(badElemProfile.chatProtocolFacts().hasNonObjectMessage());
        assertTrue(badElemProfile.reusablePrefixTokens() >= 100L);
        assertTrue(badElemProfile.reusablePrefixTokens() < badElemProfile.estimatedInputTokens());
    }

    @Test
    void splitsResponsesReusablePrefixAcrossStringAndParallelFunctionCallArrays() {
        // 1) input 为字符串时仅 instructions + tools 计入可复用前缀
        String strBody = "{\"model\":\"auto\",\"instructions\":\"" + "You are a coding assistant. ".repeat(50)
                + "\",\"input\":\"" + "Write a parser. ".repeat(60) + "\"}";
        RequestProfile strProfile = extractor.extract(strBody, ModelOperation.RESPONSES);
        assertTrue(strProfile.reusablePrefixTokens() > 200L);
        assertTrue(strProfile.reusablePrefixTokens() < strProfile.estimatedInputTokens());

        // 2) input 为数组且末尾为 reasoning + 2 条并行 function_call + 2 条并行 function_call_output
        String arrBody = "{\"model\":\"auto\",\"instructions\":\"Base instructions.\","
                + "\"input\":["
                + "{\"role\":\"user\",\"content\":\"" + "Historical project spec. ".repeat(120) + "\"},"
                + "{\"type\":\"function_call\",\"name\":\"search\",\"arguments\":\"{\\\"q\\\":\\\"history\\\"}\"},"
                + "{\"type\":\"function_call_output\",\"output\":\"" + "history_result ".repeat(200) + "\"},"
                + "{\"type\":\"reasoning\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"" + "thinking ".repeat(100) + "\"}]},"
                + "{\"type\":\"function_call\",\"name\":\"read\",\"arguments\":\"{\\\"f\\\":\\\"a\\\"}\"},"
                + "{\"type\":\"function_call\",\"name\":\"read\",\"arguments\":\"{\\\"f\\\":\\\"b\\\"}\"},"
                + "{\"type\":\"function_call_output\",\"output\":\"" + "fresh_out_a ".repeat(200) + "\"},"
                + "{\"type\":\"function_call_output\",\"output\":\"" + "fresh_out_b ".repeat(200) + "\"}"
                + "]}";
        RequestProfile arrProfile = extractor.extract(arrBody, ModelOperation.RESPONSES);
        assertTrue(arrProfile.reusablePrefixTokens() >= 1_000L, "前置历史消息与旧工具轮应归入可复用前缀");
        assertTrue(arrProfile.estimatedInputTokens() - arrProfile.reusablePrefixTokens() >= 1_000L,
                "最新一轮 reasoning + 并行 function_call + function_call_output 应整体归入本轮新输入");
    }

    @Test
    void extractsPromptCacheKeyTolerantlyAndValidatesPreviousResponseIdAndRedactsToString() {
        // 合法 prompt_cache_key（两端空格裁剪）与脱敏
        RequestProfile validPck = extractor.extract(
                "{\"model\":\"auto\",\"prompt_cache_key\":\"  secret_pck_7788  \",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertEquals("secret_pck_7788", validPck.promptCacheKey());
        assertFalse(validPck.hasInvalidPromptCacheKey());
        assertFalse(validPck.toString().contains("secret_pck_7788"));

        // 显式 null 视为未提供（非非法跳过）
        RequestProfile nullPck = extractor.extract(
                "{\"model\":\"auto\",\"prompt_cache_key\":null,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        assertEquals(null, nullPck.promptCacheKey());
        assertFalse(nullPck.hasInvalidPromptCacheKey());

        // 非字符串、空白、含控制字符（含末尾换行）、超长 257 字符、海量前后空白填充（>512 原始字符）均宽容标记 invalid 而不抛异常
        String[] badPckValues = {
                "123", "\"   \"", "\"abc\\n\"", "\"" + "k".repeat(257) + "\"",
                "\"" + " ".repeat(600) + "ok" + " ".repeat(600) + "\""
        };
        for (String badVal : badPckValues) {
            RequestProfile p = extractor.extract(
                    "{\"model\":\"auto\",\"prompt_cache_key\":" + badVal
                            + ",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    ModelOperation.CHAT_COMPLETIONS);
            assertEquals(null, p.promptCacheKey());
            assertTrue(p.hasInvalidPromptCacheKey(), "应宽容跳过非法 prompt_cache_key: " + badVal);
        }

        // Responses previous_response_id：合法提取并脱敏；非字符串抛 400 A000811；空白/超长/控制字符/海量空白填充标记 invalid
        RequestProfile validPrev = extractor.extract(
                "{\"model\":\"auto\",\"previous_response_id\":\" resp_secret_9900 \",\"input\":\"next\"}",
                ModelOperation.RESPONSES);
        assertEquals("resp_secret_9900", validPrev.previousResponseId());
        assertFalse(validPrev.hasInvalidPreviousResponseId());
        assertFalse(validPrev.toString().contains("resp_secret_9900"));

        ClientException nonStringPrev = assertThrows(ClientException.class, () -> extractor.extract(
                "{\"model\":\"auto\",\"previous_response_id\":12345,\"input\":\"next\"}",
                ModelOperation.RESPONSES));
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID.code(), nonStringPrev.getErrorCode());

        for (String badPrev : new String[]{
                "\"   \"", "\"resp_1\\r\\n\"", "\"" + "r".repeat(257) + "\"",
                "\"" + " ".repeat(600) + "resp_ok" + "\""
        }) {
            RequestProfile p = extractor.extract(
                    "{\"model\":\"auto\",\"previous_response_id\":" + badPrev + ",\"input\":\"next\"}",
                    ModelOperation.RESPONSES);
            assertEquals(null, p.previousResponseId());
            assertTrue(p.hasInvalidPreviousResponseId(), "应标记无效 previous_response_id: " + badPrev);
        }
    }
}
