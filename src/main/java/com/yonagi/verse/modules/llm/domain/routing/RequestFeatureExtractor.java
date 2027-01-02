package com.yonagi.verse.modules.llm.domain.routing;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.util.JsonNumbers;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 双协议请求特征提取器（完整支持 {@code CHAT_COMPLETIONS} 与 {@code RESPONSES}）。
 *
 * <p>为防范超长输入引发正则回溯（ReDoS），正则与关键词特征扫描严格限制在有界切片内，
 * 全量文本仅做线性长度累加估算 Token；全部正则表达式均预编译为不可变静态常量；
 * 全部结构字段读取均显式检查 JSON 类型，畸形字段类型统一返回客户端 400 错误而非 Fastjson2 500。</p>
 */
@Component
public class RequestFeatureExtractor {

    /** 能力标签：工具调用。 */
    public static final String TAG_TOOL_CALLING = "tool-calling";
    /** 能力标签：图像理解。 */
    public static final String TAG_IMAGE_UNDERSTANDING = "image-understanding";
    /** 能力标签：音频输入。 */
    public static final String TAG_AUDIO_INPUT = "audio-input";
    /** 能力标签：结构化输出。 */
    public static final String TAG_STRUCTURED_OUTPUT = "structured-output";
    /** 能力标签：深度推理。 */
    public static final String TAG_REASONING = "reasoning";

    /** 系统提示词特征扫描独立预算（避免长 System Prompt 饿死用户问题扫描）。 */
    private static final int MAX_SYSTEM_SCAN_CHARS = 1_500;
    /** 用户消息特征扫描独立预算（优先扫描最新一轮用户问题）。 */
    private static final int MAX_USER_SCAN_CHARS = 3_000;
    /** 单张多模态图片保守估算输入 Token 数。 */
    private static final long IMAGE_ESTIMATED_TOKENS = 1_024L;
    /** 单段多模态音频保守估算输入 Token 数。 */
    private static final long AUDIO_ESTIMATED_TOKENS = 512L;
    /** 仅扫描最近 N 条用户消息做文本复杂度分析。 */
    private static final int RECENT_USER_TURNS_FOR_SCAN = 3;
    /** 净化后供本地语义向量编码的文本字符上界（超长输入保留有界头尾窗口以配合分词器 Head+Tail）。 */
    private static final int MAX_SEMANTIC_CHARS = 2_000;
    /** 超长文本触发头尾拼接清洗时保留的尾部字符配额（配合 1400 字符头部与 1 字符换行共 2000 字符）。 */
    private static final int TAIL_SEMANTIC_CHARS = 599;
    /** 超长文本触发头尾拼接清洗时的最低配额阈值（过短配额不拆分头尾）。 */
    private static final int MIN_HEAD_TAIL_SPLIT_CHARS = 400;
    /** 尾部窗口清洗扫描的原始文本字符上界（保证单次清洗严格 O(1) 有界）。 */
    private static final int TAIL_RAW_SCAN_WINDOW_CHARS = 3_200;
    /** data URI 的 MIME 头最大检查窗口长度（防止不含 ;base64, 的 data: 触发 O(K*N) 退化）。 */
    private static final int MAX_DATA_URI_HEADER_CHARS = 128;
    /** data URI Base64 标记。 */
    private static final String DATA_URI_BASE64_MARKER = ";base64,";
    /** 触发前置拼接倒数第 2 轮用户文本的极短最新提问阈值（如“继续”“为什么”）。 */
    private static final int SHORT_LATEST_TURN_CHARS = 20;
    /** URL 替换阈值长度。 */
    private static final int LONG_URL_THRESHOLD = 40;
    /** {@code prompt_cache_key} 与 {@code previous_response_id} 最大允许长度（防大字符串哈希 DoS）。 */
    public static final int MAX_NATIVE_SESSION_KEY_LENGTH = 256;
    /** 原始未去空白字符串的最大扫描长度上界（防海量前后空白填充引发线性扫描与大串拷贝）。 */
    private static final int MAX_RAW_NATIVE_SESSION_KEY_LENGTH = MAX_NATIVE_SESSION_KEY_LENGTH * 2;

    private static final Set<String> SYSTEM_ALLOWED_KEYS = Set.of("role", "content");
    private static final Set<String> USER_ASSISTANT_ALLOWED_KEYS = Set.of("role", "content", "tool_calls");
    private static final Set<String> TOOL_ALLOWED_KEYS = Set.of("role", "tool_call_id", "content");

    private static final Pattern CODE_FENCE_PATTERN = Pattern.compile("```");
    private static final Pattern STACK_TRACE_PATTERN = Pattern.compile(
            "(Exception|Traceback|NullPointerException|StackOverflow|at\\s+[a-zA-Z0-9_.$]+\\(|Caused by:|TypeError|SyntaxError)");
    private static final Pattern CODE_KEYWORD_PATTERN = Pattern.compile(
            "(?:(?<![a-zA-Z0-9_])@Transactional\\b|\\b(?:public\\s+class|private\\s+final|function\\s+\\w+|async\\s+def|import\\s+[\\w.]+|CREATE\\s+TABLE|kubectl|Dockerfile|interface\\s+\\w+)\\b|\\bSELECT\\s+(?:\\*\\s+FROM\\s+[a-zA-Z0-9_.\"`]+|[a-zA-Z0-9_.,`\"\\s()]+\\s+FROM\\s+[a-zA-Z0-9_.\"`]+(?:\\s+(?:WHERE|JOIN|INNER|LEFT|RIGHT|GROUP|ORDER|LIMIT|HAVING|AS|ON)\\b|;)))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_INTENT_CN_PATTERN = Pattern.compile(
            "(重构|排查|根因|调试|优化代码|死锁|并发|单元测试|性能瓶颈|代码审查|修复\\s*bug|架构设计|设计模式|SQL\\s*优化)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MATH_LATEX_PATTERN = Pattern.compile(
            "(\\\\frac|\\\\sum|\\\\int|\\\\forall|\\\\exists|\\\\implies|\\$\\$|证明|反证法|数学归纳法|时间复杂度|空间复杂度|动态规划|状态转移|推导|博弈论|纳什均衡|定理|约束优化|算法设计)");
    private static final Pattern REASONING_EN_PATTERN = Pattern.compile(
            "\\b(prove|proof|theorem|derive|step[- ]by[- ]step|root cause|trade[- ]?off|complexity analysis|dynamic programming|mathematical induction|formal verification|counterexample)\\b",
            Pattern.CASE_INSENSITIVE);

    /**
     * 前置校验输出 Token 上限字段的正整数语法，防止畸形输入混入候选过滤产生误导性错误码。
     *
     * @param body      原始请求 JSON
     * @param operation 客户端操作
     * @return 显式指定的输出上限最大值（未指定返回 {@code null}）
     */
    public Long validateAndExtractRequestedMaxOutput(String body, ModelOperation operation) {
        JSONObject json = parseJsonObject(body);
        return extractRequestedMaxOutput(json, operation);
    }

    /**
     * 从原始请求 JSON 提取完整的 {@link RequestProfile}。
     *
     * @param body      原始请求 JSON 字符串
     * @param operation 客户端操作（CHAT_COMPLETIONS / RESPONSES）
     * @return 不可变请求特征快照
     */
    public RequestProfile extract(String body, ModelOperation operation) {
        JSONObject json = parseJsonObject(body);
        boolean stream = optionalBoolean(json, "stream");
        Set<String> topLevelKeys = Collections.unmodifiableSet(new LinkedHashSet<>(json.keySet()));
        Long requestedMaxOutput = extractRequestedMaxOutput(json, operation);

        if (operation == ModelOperation.RESPONSES) {
            return extractResponses(json, stream, topLevelKeys, requestedMaxOutput);
        }
        return extractChat(json, stream, topLevelKeys, requestedMaxOutput);
    }

    private RequestProfile extractChat(JSONObject json, boolean stream,
                                       Set<String> topLevelKeys, Long requestedMaxOutput) {
        Set<String> messageKeys = new LinkedHashSet<>();
        Set<String> messageRoles = new LinkedHashSet<>();
        Set<String> requiredTags = new LinkedHashSet<>();
        Set<String> declaredToolCallIds = new HashSet<>();

        boolean hasMultimodal = false;
        boolean hasEmptyNonToolContent = false;
        boolean hasInvalidToolCallArgs = false;
        boolean hasToolRoleHistory = false;
        boolean hasUnmatchedToolCallId = false;

        boolean hasNonObjectMessage = false;
        boolean hasMissingMessageRole = false;
        boolean hasRoleDisallowedMessageKeys = false;
        boolean hasMissingOrNullRequiredContent = false;
        boolean hasEmptyContentWithToolCalls = false;
        boolean hasEmptyAssistantBlocks = false;
        boolean hasMalformedToolCall = false;
        boolean hasNonStringContent = false;

        long tokenUnits = 0L;
        int turnCount = 0;
        int systemPromptLength = 0;
        StringBuilder systemScan = new StringBuilder();
        List<String> userTexts = new ArrayList<>();
        List<MessageSpan> messageSpans = new ArrayList<>();

        JSONArray messages = optionalJsonArray(json, "messages");
        boolean messagesMissingOrNull = messages == null;
        boolean messagesEmpty = messages != null && messages.isEmpty();

        if (messages != null) {
            for (Object item : messages) {
                if (!(item instanceof JSONObject message)) {
                    hasNonObjectMessage = true;
                    continue;
                }
                long msgTokens = 0L;
                messageKeys.addAll(message.keySet());
                String role = optionalStringOrNull(message, "role");
                if (role == null) {
                    hasMissingMessageRole = true;
                } else {
                    messageRoles.add(role);
                }

                JSONArray toolCalls = optionalJsonArray(message, "tool_calls");
                if (isRoleDisallowedMessage(role, message.keySet(), toolCalls)) {
                    hasRoleDisallowedMessageKeys = true;
                }

                if (toolCalls != null) {
                    for (Object callObj : toolCalls) {
                        if (!(callObj instanceof JSONObject call)) {
                            hasMalformedToolCall = true;
                            continue;
                        }
                        String callType = optionalStringOrNull(call, "type");
                        JSONObject fn = optionalJsonObject(call, "function");
                        if (!"function".equals(callType) || fn == null) {
                            hasMalformedToolCall = true;
                        }
                        if (fn != null) {
                            String id = optionalStringOrNull(call, "id");
                            String fnName = optionalStringOrNull(fn, "name");
                            if (id != null && !id.isBlank() && fnName != null) {
                                declaredToolCallIds.add(id);
                            }
                            String args = optionalStringOrNull(fn, "arguments");
                            msgTokens += estimateTextTokens(args);
                            if (!isValidJsonText(args)) {
                                hasInvalidToolCallArgs = true;
                            }
                        }
                    }
                }
                if ("tool".equals(role)) {
                    hasToolRoleHistory = true;
                    String toolCallId = optionalStringOrNull(message, "tool_call_id");
                    if (toolCallId == null || !declaredToolCallIds.contains(toolCallId)) {
                        hasUnmatchedToolCallId = true;
                    }
                }

                Object content = message.get("content");
                if (content instanceof String text) {
                    msgTokens += estimateTextTokens(text);
                    if (text.isEmpty()) {
                        if ("assistant".equals(role) && toolCalls != null) {
                            hasEmptyContentWithToolCalls = true;
                        } else if ("user".equals(role) || "assistant".equals(role)) {
                            hasEmptyNonToolContent = true;
                        }
                    }
                    if ("system".equals(role) || "developer".equals(role)) {
                        systemPromptLength += text.length();
                        appendBounded(systemScan, text, MAX_SYSTEM_SCAN_CHARS);
                    } else if ("user".equals(role)) {
                        turnCount++;
                        userTexts.add(text);
                    }
                } else if (content instanceof JSONArray parts) {
                    hasNonStringContent = true;
                    StringBuilder partText = new StringBuilder();
                    for (Object partObj : parts) {
                        if (!(partObj instanceof JSONObject part)) {
                            hasMultimodal = true;
                            continue;
                        }
                        String type = optionalStringOrNull(part, "type");
                        if ("text".equals(type)) {
                            String text = optionalStringOrNull(part, "text");
                            if (text != null) {
                                msgTokens += estimateTextTokens(text);
                                appendBounded(partText, text, MAX_USER_SCAN_CHARS);
                            }
                        } else if ("image_url".equals(type) || "input_image".equals(type)) {
                            hasMultimodal = true;
                            requiredTags.add(TAG_IMAGE_UNDERSTANDING);
                            msgTokens += IMAGE_ESTIMATED_TOKENS;
                        } else if ("input_audio".equals(type) || "audio".equals(type)) {
                            hasMultimodal = true;
                            requiredTags.add(TAG_AUDIO_INPUT);
                            msgTokens += AUDIO_ESTIMATED_TOKENS;
                        } else {
                            hasMultimodal = true;
                        }
                    }
                    if ("system".equals(role) || "developer".equals(role)) {
                        systemPromptLength += partText.length();
                        appendBounded(systemScan, partText.toString(), MAX_SYSTEM_SCAN_CHARS);
                    } else if ("user".equals(role)) {
                        turnCount++;
                        userTexts.add(partText.toString());
                    }
                } else if (content != null) {
                    hasNonStringContent = true;
                    hasMultimodal = true;
                } else {
                    // content 缺失或显式为 null：除携带非空 tool_calls 的 assistant 外，原生适配器均视为不合法正文。
                    if ("assistant".equals(role)) {
                        if (toolCalls == null) {
                            hasMissingOrNullRequiredContent = true;
                        } else if (toolCalls.isEmpty()) {
                            hasEmptyAssistantBlocks = true;
                        }
                    } else {
                        hasMissingOrNullRequiredContent = true;
                    }
                }
                tokenUnits += msgTokens;
                messageSpans.add(new MessageSpan(role, msgTokens));
            }
        }

        ToolInspection tools = inspectTools(optionalJsonArray(json, "tools"), requiredTags);
        tokenUnits += tools.estimatedTokens();
        long estimatedInputTokens = Math.max(1L, tokenUnits);
        long reusablePrefixTokens = Math.max(0L, Math.min(
                computeChatReusablePrefixTokens(messageSpans, tools.estimatedTokens()),
                estimatedInputTokens));
        KeyExtraction promptCacheKey = extractPromptCacheKey(json);
        RequestProfile.ToolChoiceKind toolChoiceKind = classifyToolChoice(json);

        JSONObject responseFormat = optionalJsonObject(json, "response_format");
        if (responseFormat != null) {
            String formatType = optionalStringOrNull(responseFormat, "type");
            if ("json_object".equals(formatType) || "json_schema".equals(formatType)) {
                requiredTags.add(TAG_STRUCTURED_OUTPUT);
            }
        }

        boolean explicitReasoning = isHighOrMediumEffort(optionalStringOrNull(json, "reasoning_effort"));
        boolean hasNonStringOrArrayStop = json.containsKey("stop")
                && json.get("stop") != null
                && !(json.get("stop") instanceof String)
                && !(json.get("stop") instanceof JSONArray);
        boolean hasUnsupportedNumericParams = hasUnsupportedNativeNumericParams(json, requestedMaxOutput);

        String scanSample = buildScanSample(systemScan.toString(), userTexts);
        String semanticText = buildSemanticText(systemScan.toString(), userTexts);
        int codeSignal = computeCodeSignal(scanSample);
        int reasoningSignal = computeReasoningSignal(scanSample);

        RequestProfile.ChatProtocolFacts chatFacts = new RequestProfile.ChatProtocolFacts(
                messagesMissingOrNull,
                messagesEmpty,
                hasNonObjectMessage,
                hasMissingMessageRole,
                hasRoleDisallowedMessageKeys,
                hasMissingOrNullRequiredContent,
                hasEmptyContentWithToolCalls,
                hasEmptyAssistantBlocks,
                tools.hasMalformedToolDefinition(),
                hasMalformedToolCall,
                tools.hasNonObjectOrMissingParameters(),
                hasNonStringContent,
                hasUnsupportedNumericParams
        );

        return new RequestProfile(
                ModelOperation.CHAT_COMPLETIONS,
                stream,
                topLevelKeys,
                Collections.unmodifiableSet(messageKeys),
                Collections.unmodifiableSet(messageRoles),
                toolChoiceKind,
                hasMultimodal,
                hasEmptyNonToolContent,
                hasInvalidToolCallArgs,
                tools.hasNonObjectOrMissingParameters(),
                hasNonStringOrArrayStop,
                hasToolRoleHistory,
                hasUnmatchedToolCallId,
                Collections.unmodifiableSet(requiredTags),
                estimatedInputTokens,
                requestedMaxOutput,
                turnCount,
                systemPromptLength,
                tools.count(),
                codeSignal,
                reasoningSignal,
                explicitReasoning,
                chatFacts,
                semanticText,
                reusablePrefixTokens,
                promptCacheKey.value(),
                promptCacheKey.invalid(),
                null,
                false
        );
    }

    private RequestProfile extractResponses(JSONObject json, boolean stream,
                                            Set<String> topLevelKeys, Long requestedMaxOutput) {
        KeyExtraction previousResponseId = extractPreviousResponseId(json);
        KeyExtraction promptCacheKey = extractPromptCacheKey(json);
        Set<String> requiredTags = new LinkedHashSet<>();
        boolean hasMultimodal = false;
        boolean hasToolRoleHistory = false;
        long tokenUnits = 0L;
        long instructionsTokens = 0L;
        int turnCount = 0;
        int systemPromptLength = 0;
        StringBuilder systemScan = new StringBuilder();
        List<String> userTexts = new ArrayList<>();
        List<MessageSpan> inputSpans = new ArrayList<>();

        String instructions = optionalStringOrNull(json, "instructions");
        if (instructions != null && !instructions.isEmpty()) {
            systemPromptLength = instructions.length();
            instructionsTokens = estimateTextTokens(instructions);
            tokenUnits += instructionsTokens;
            appendBounded(systemScan, instructions, MAX_SYSTEM_SCAN_CHARS);
        }

        Object input = json.get("input");
        if (input instanceof String text) {
            tokenUnits += estimateTextTokens(text);
            turnCount = 1;
            userTexts.add(text);
        } else if (input instanceof JSONArray items) {
            for (Object itemObj : items) {
                if (itemObj instanceof String text) {
                    long itemTokens = estimateTextTokens(text);
                    tokenUnits += itemTokens;
                    turnCount++;
                    userTexts.add(text);
                    inputSpans.add(new MessageSpan("user", itemTokens));
                    continue;
                }
                if (!(itemObj instanceof JSONObject item)) {
                    continue;
                }
                String itemType = optionalStringOrNull(item, "type");
                if ("function_call".equals(itemType)) {
                    hasToolRoleHistory = true;
                    long itemTokens = estimateTextTokens(optionalStringOrNull(item, "name"))
                            + estimateTextTokens(optionalStringOrNull(item, "arguments"));
                    tokenUnits += itemTokens;
                    inputSpans.add(new MessageSpan("function_call", itemTokens));
                    continue;
                }
                if ("function_call_output".equals(itemType)) {
                    hasToolRoleHistory = true;
                    long itemTokens = estimateTextTokens(optionalStringOrNull(item, "output"));
                    tokenUnits += itemTokens;
                    inputSpans.add(new MessageSpan("function_call_output", itemTokens));
                    continue;
                }
                if ("reasoning".equals(itemType)) {
                    long itemTokens = estimateReasoningItemTokens(item);
                    tokenUnits += itemTokens;
                    inputSpans.add(new MessageSpan("reasoning", itemTokens));
                    continue;
                }
                String role = optionalStringOrNull(item, "role");
                Object content = item.get("content");
                long itemTokens = 0L;
                if (content instanceof String text) {
                    itemTokens += estimateTextTokens(text);
                    if ("system".equals(role) || "developer".equals(role)) {
                        systemPromptLength += text.length();
                        appendBounded(systemScan, text, MAX_SYSTEM_SCAN_CHARS);
                    } else if (role == null || "user".equals(role)) {
                        turnCount++;
                        userTexts.add(text);
                    }
                } else if (content instanceof JSONArray parts) {
                    StringBuilder partText = new StringBuilder();
                    for (Object partObj : parts) {
                        if (!(partObj instanceof JSONObject part)) {
                            continue;
                        }
                        String partType = optionalStringOrNull(part, "type");
                        if ("input_text".equals(partType) || "text".equals(partType) || "output_text".equals(partType)) {
                            String text = optionalStringOrNull(part, "text");
                            if (text != null) {
                                itemTokens += estimateTextTokens(text);
                                appendBounded(partText, text, MAX_USER_SCAN_CHARS);
                            }
                        } else if ("input_image".equals(partType) || "image_url".equals(partType)) {
                            hasMultimodal = true;
                            requiredTags.add(TAG_IMAGE_UNDERSTANDING);
                            itemTokens += IMAGE_ESTIMATED_TOKENS;
                        } else if ("input_audio".equals(partType) || "audio".equals(partType)) {
                            hasMultimodal = true;
                            requiredTags.add(TAG_AUDIO_INPUT);
                            itemTokens += AUDIO_ESTIMATED_TOKENS;
                        }
                    }
                    if ("system".equals(role) || "developer".equals(role)) {
                        systemPromptLength += partText.length();
                        appendBounded(systemScan, partText.toString(), MAX_SYSTEM_SCAN_CHARS);
                    } else if (role == null || "user".equals(role)) {
                        turnCount++;
                        userTexts.add(partText.toString());
                    }
                }
                tokenUnits += itemTokens;
                inputSpans.add(new MessageSpan(role == null ? "user" : role, itemTokens));
            }
        }

        ToolInspection tools = inspectTools(optionalJsonArray(json, "tools"), requiredTags);
        tokenUnits += tools.estimatedTokens();
        long estimatedInputTokens = Math.max(1L, tokenUnits);
        long reusablePrefixTokens = Math.max(0L, Math.min(
                computeResponsesReusablePrefixTokens(inputSpans, instructionsTokens, tools.estimatedTokens()),
                estimatedInputTokens));
        RequestProfile.ToolChoiceKind toolChoiceKind = classifyToolChoice(json);

        JSONObject textObj = optionalJsonObject(json, "text");
        if (textObj != null) {
            JSONObject format = optionalJsonObject(textObj, "format");
            if (format != null) {
                String formatType = optionalStringOrNull(format, "type");
                if ("json_object".equals(formatType) || "json_schema".equals(formatType)) {
                    requiredTags.add(TAG_STRUCTURED_OUTPUT);
                }
            }
        }

        JSONObject reasoningObj = optionalJsonObject(json, "reasoning");
        boolean explicitReasoning = reasoningObj != null
                && isHighOrMediumEffort(optionalStringOrNull(reasoningObj, "effort"));

        String scanSample = buildScanSample(systemScan.toString(), userTexts);
        String semanticText = buildSemanticText(systemScan.toString(), userTexts);
        int codeSignal = computeCodeSignal(scanSample);
        int reasoningSignal = computeReasoningSignal(scanSample);

        return new RequestProfile(
                ModelOperation.RESPONSES,
                stream,
                topLevelKeys,
                Set.of(),
                Set.of(),
                toolChoiceKind,
                hasMultimodal,
                false,
                false,
                tools.hasNonObjectOrMissingParameters(),
                false,
                hasToolRoleHistory,
                false,
                Collections.unmodifiableSet(requiredTags),
                estimatedInputTokens,
                requestedMaxOutput,
                turnCount,
                systemPromptLength,
                tools.count(),
                codeSignal,
                reasoningSignal,
                explicitReasoning,
                RequestProfile.ChatProtocolFacts.EMPTY,
                semanticText,
                reusablePrefixTokens,
                promptCacheKey.value(),
                promptCacheKey.invalid(),
                previousResponseId.value(),
                previousResponseId.invalid()
        );
    }

    private JSONObject parseJsonObject(String body) {
        if (body == null || body.isBlank()) {
            throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_FOUND);
        }
        try {
            JSONObject json = JSON.parseObject(body);
            if (json == null) {
                throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_FOUND);
            }
            return json;
        } catch (ClientException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ClientException("请求体不是合法 JSON 对象", LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }
    }

    private Long extractRequestedMaxOutput(JSONObject json, ModelOperation operation) {
        String[] fields = operation == ModelOperation.RESPONSES
                ? new String[]{"max_output_tokens"}
                : new String[]{"max_tokens", "max_completion_tokens"};
        Long maxVal = null;
        for (String field : fields) {
            Object raw = json.get(field);
            if (raw == null) {
                continue;
            }
            if (!JsonNumbers.isPositiveInteger(raw, Long.MAX_VALUE)) {
                throw new ClientException("参数 " + field + " 必须为正整数",
                        LlmForwardErrorCodeEnum.OUTPUT_TOKEN_LIMIT_INVALID);
            }
            long parsed = ((Number) raw).longValue();
            maxVal = maxVal == null ? parsed : Math.max(maxVal, parsed);
        }
        return maxVal;
    }

    private ToolInspection inspectTools(JSONArray tools, Set<String> requiredTags) {
        if (tools == null || tools.isEmpty()) {
            return new ToolInspection(0, 0L, false, false);
        }
        requiredTags.add(TAG_TOOL_CALLING);
        boolean nonObjectOrMissingParams = false;
        boolean malformedToolDef = false;
        long tokens = estimateTextTokens(tools.toJSONString());
        for (Object item : tools) {
            if (!(item instanceof JSONObject tool)) {
                malformedToolDef = true;
                continue;
            }
            String toolType = optionalStringOrNull(tool, "type");
            JSONObject fn = optionalJsonObject(tool, "function");
            if (!"function".equals(toolType) || fn == null) {
                malformedToolDef = true;
            }
            if (fn != null) {
                Object params = fn.get("parameters");
                if (!(params instanceof JSONObject)) {
                    nonObjectOrMissingParams = true;
                }
            }
        }
        return new ToolInspection(tools.size(), tokens, nonObjectOrMissingParams, malformedToolDef);
    }

    /**
     * 按原生适配器精确规则分类 {@code tool_choice}：区分键缺失与显式 {@code null}，不做大小写或首尾空白归一化。
     */
    private RequestProfile.ToolChoiceKind classifyToolChoice(JSONObject json) {
        if (!json.containsKey("tool_choice")) {
            return RequestProfile.ToolChoiceKind.ABSENT;
        }
        Object raw = json.get("tool_choice");
        if (raw instanceof String value) {
            return switch (value) {
                case "auto" -> RequestProfile.ToolChoiceKind.AUTO;
                case "none" -> RequestProfile.ToolChoiceKind.NONE;
                case "required" -> RequestProfile.ToolChoiceKind.REQUIRED;
                default -> RequestProfile.ToolChoiceKind.OTHER;
            };
        }
        if (raw instanceof JSONObject) {
            return RequestProfile.ToolChoiceKind.SPECIFIC_OBJECT;
        }
        return RequestProfile.ToolChoiceKind.OTHER;
    }

    private boolean isRoleDisallowedMessage(String role, Set<String> keys, JSONArray toolCalls) {
        if (role == null) {
            return false;
        }
        return switch (role) {
            case "system", "developer" -> !SYSTEM_ALLOWED_KEYS.containsAll(keys);
            case "user" -> !USER_ASSISTANT_ALLOWED_KEYS.containsAll(keys) || toolCalls != null;
            case "assistant" -> !USER_ASSISTANT_ALLOWED_KEYS.containsAll(keys);
            case "tool" -> !TOOL_ALLOWED_KEYS.containsAll(keys);
            default -> false;
        };
    }

    private boolean hasUnsupportedNativeNumericParams(JSONObject json, Long requestedMaxOutput) {
        if (requestedMaxOutput != null && requestedMaxOutput > Integer.MAX_VALUE) {
            return true;
        }
        Object temp = json.get("temperature");
        if (temp != null && !(temp instanceof Number)) {
            return true;
        }
        Object topP = json.get("top_p");
        return topP != null && !(topP instanceof Number);
    }

    private boolean optionalBoolean(JSONObject obj, String key) {
        Object raw = obj.get(key);
        if (raw == null) {
            return false;
        }
        if (raw instanceof Boolean value) {
            return value;
        }
        throw new ClientException("参数 " + key + " 必须为布尔值", LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID);
    }

    private JSONArray optionalJsonArray(JSONObject obj, String key) {
        Object raw = obj.get(key);
        if (raw == null) {
            return null;
        }
        if (raw instanceof JSONArray array) {
            return array;
        }
        throw new ClientException("参数 " + key + " 必须为 JSON 数组", LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID);
    }

    private JSONObject optionalJsonObject(JSONObject obj, String key) {
        Object raw = obj.get(key);
        if (raw == null) {
            return null;
        }
        if (raw instanceof JSONObject child) {
            return child;
        }
        throw new ClientException("参数 " + key + " 必须为 JSON 对象", LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID);
    }

    private String optionalStringOrNull(JSONObject obj, String key) {
        Object raw = obj.get(key);
        return raw instanceof String text ? text : null;
    }

    private boolean isHighOrMediumEffort(String effort) {
        if (effort == null || effort.isBlank()) {
            return false;
        }
        String normalized = effort.trim().toLowerCase(Locale.ROOT);
        return "medium".equals(normalized) || "high".equals(normalized) || "xhigh".equals(normalized);
    }

    private boolean isValidJsonText(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        try {
            return JSON.parse(text) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private String buildScanSample(String systemText, List<String> userTexts) {
        // 系统提示词与用户消息分配独立预算，且用户消息从最新一轮逆序扫描，防止长 System Prompt 饿死当前问题。
        StringBuilder userBuf = new StringBuilder();
        if (!userTexts.isEmpty()) {
            int startIdx = Math.max(0, userTexts.size() - RECENT_USER_TURNS_FOR_SCAN);
            for (int i = userTexts.size() - 1; i >= startIdx; i--) {
                if (userBuf.length() >= MAX_USER_SCAN_CHARS) {
                    break;
                }
                if (!userBuf.isEmpty()) {
                    userBuf.append('\n');
                }
                appendBounded(userBuf, userTexts.get(i), MAX_USER_SCAN_CHARS);
            }
        }
        StringBuilder systemBuf = new StringBuilder();
        appendBounded(systemBuf, systemText, MAX_SYSTEM_SCAN_CHARS);
        if (systemBuf.isEmpty()) {
            return userBuf.toString();
        }
        if (userBuf.isEmpty()) {
            return systemBuf.toString();
        }
        return userBuf.append('\n').append(systemBuf).toString();
    }

    /**
     * 以严格 O(N) 线性扫描提取净化语义文本：
     * 默认取最新 1 轮用户文本（不足 20 字符时优先保留清洗后的最新追问，再按剩余配额拼接倒数第 2 轮），
     * 仅用户全空时回退 system 摘要；单段文本超出字符上界时保留有界头尾窗口，确保下游分词器
     * {@code tokenizeHeadTail} 仍可看到真实结尾核心提问。
     */
    static String buildSemanticText(String systemText, List<String> userTexts) {
        String latestUser = null;
        String prevUser = null;
        if (userTexts != null) {
            for (int i = userTexts.size() - 1; i >= 0; i--) {
                String candidate = userTexts.get(i);
                if (candidate == null || candidate.isBlank()) {
                    continue;
                }
                if (latestUser == null) {
                    latestUser = candidate;
                } else {
                    prevUser = candidate;
                    break;
                }
            }
        }
        if (latestUser != null) {
            // 仅当最新一轮极短（<= 64 字符内再判 trim 长度 < 20）时拼接上一轮：先清洗最新追问再按剩余配额清洗前文，
            // 既避免超长 prevUser + latestUser 大字符串拷贝，也保证最新追问永不被头部截断丢弃。
            if (latestUser.length() <= 64 && latestUser.trim().length() < SHORT_LATEST_TURN_CHARS && prevUser != null) {
                String cleanedLatest = cleanSemanticLinear(latestUser, MAX_SEMANTIC_CHARS);
                if (cleanedLatest.isEmpty()) {
                    return cleanSemanticWithHeadTail(prevUser, MAX_SEMANTIC_CHARS);
                }
                int prevBudget = MAX_SEMANTIC_CHARS - cleanedLatest.length() - 1;
                if (prevBudget <= 0) {
                    return cleanedLatest;
                }
                String cleanedPrev = cleanSemanticWithHeadTail(prevUser, prevBudget);
                if (cleanedPrev.isEmpty()) {
                    return cleanedLatest;
                }
                return cleanedPrev + "\n" + cleanedLatest;
            }
            return cleanSemanticWithHeadTail(latestUser, MAX_SEMANTIC_CHARS);
        }
        if (systemText != null && !systemText.isBlank()) {
            return cleanSemanticWithHeadTail(systemText, MAX_SEMANTIC_CHARS);
        }
        return "";
    }

    /**
     * 对单段文本执行线性清洗；若正文超出 {@code maxChars}，保留头部窗口与末尾有界窗口（约 1400 + 599 字符），
     * 避免超长背景文档遮蔽末尾核心问题。
     */
    static String cleanSemanticWithHeadTail(String raw, int maxChars) {
        if (raw == null || raw.isEmpty() || maxChars <= 0) {
            return "";
        }
        CleanSlice headFull = cleanSemanticLinearSlice(raw, 0, raw.length(), maxChars, true);
        if (!headFull.truncated() || maxChars < MIN_HEAD_TAIL_SPLIT_CHARS) {
            return headFull.text();
        }
        int tailBudget = Math.min(TAIL_SEMANTIC_CHARS, Math.max(1, maxChars / 3 - 1));
        int headBudget = maxChars - 1 - tailBudget;
        if (headBudget <= 0) {
            return headFull.text();
        }
        int tailRawStart = Math.max(headFull.nextIndex(), raw.length() - TAIL_RAW_SCAN_WINDOW_CHARS);
        if (tailRawStart < raw.length() && Character.isLowSurrogate(raw.charAt(tailRawStart))) {
            tailRawStart++;
        }
        if (tailRawStart >= raw.length()) {
            return headFull.text();
        }
        // 尾部切片可能从代码围栏中间开始，遇孤立 ``` 不跳过后续正文，确保结尾核心提问完整保留。
        CleanSlice tailSlice = cleanSemanticLinearSlice(
                raw, tailRawStart, raw.length(), TAIL_RAW_SCAN_WINDOW_CHARS, false);
        String tail = trimLeadingSpaces(safeSuffix(tailSlice.text(), tailBudget));
        if (tail.isEmpty()) {
            return headFull.text();
        }
        String head = trimTrailingSpaces(safePrefix(headFull.text(), headBudget));
        if (head.isEmpty()) {
            return tail;
        }
        return head + "\n" + tail;
    }

    /**
     * 线性单趟状态机清洗（零回溯正则）：压缩代码围栏、data URI Base64 附件与超长 URL，折叠连续空白并封顶字符数。
     */
    static String cleanSemanticLinear(String raw, int maxChars) {
        if (raw == null || raw.isEmpty() || maxChars <= 0) {
            return "";
        }
        return cleanSemanticLinearSlice(raw, 0, raw.length(), maxChars, true).text();
    }

    private static CleanSlice cleanSemanticLinearSlice(String raw,
                                                       int startIndex,
                                                       int endIndex,
                                                       int maxChars,
                                                       boolean skipUnclosedFenceToEnd) {
        int len = Math.min(raw.length(), endIndex);
        if (startIndex >= len || maxChars <= 0) {
            return new CleanSlice("", len, false);
        }
        StringBuilder out = new StringBuilder(Math.min(len - startIndex, maxChars));
        int i = startIndex;
        boolean prevSpace = true;

        while (i < len && out.length() < maxChars) {
            // 1) Markdown 代码围栏 ```...``` -> " [代码片段] "
            if (i + 2 < len && raw.charAt(i) == '`' && raw.charAt(i + 1) == '`' && raw.charAt(i + 2) == '`') {
                int close = raw.indexOf("```", i + 3, len);
                if (close >= 0) {
                    i = close + 3;
                } else {
                    i = skipUnclosedFenceToEnd ? len : i + 3;
                }
                prevSpace = appendPlaceholder(out, "[代码片段]", maxChars, prevSpace);
                continue;
            }
            // 2) data:.../base64,... -> " [二进制附件] "（限定 MIME 头窗口保证严格 O(N)，防恶意重复 data: 退化）
            if ((raw.charAt(i) == 'd' || raw.charAt(i) == 'D') && startsWithIgnoreCase(raw, i, "data:")) {
                int headerStart = i + 5;
                int headerLimit = Math.min(len, i + MAX_DATA_URI_HEADER_CHARS);
                int semi = raw.indexOf(DATA_URI_BASE64_MARKER, headerStart, headerLimit);
                if (semi >= headerStart && isValidDataUriHeaderSegment(raw, headerStart, semi)) {
                    i = scanNonWhitespaceEnd(raw, semi + DATA_URI_BASE64_MARKER.length(), len);
                    prevSpace = appendPlaceholder(out, "[二进制附件]", maxChars, prevSpace);
                    continue;
                }
            }
            // 3) 超长 URL http:// / https:// (> 40 chars) -> " [链接] "
            if ((raw.charAt(i) == 'h' || raw.charAt(i) == 'H')
                    && (startsWithIgnoreCase(raw, i, "http://") || startsWithIgnoreCase(raw, i, "https://"))) {
                int end = scanNonWhitespaceEnd(raw, i, len);
                if (end - i > LONG_URL_THRESHOLD) {
                    i = end;
                    prevSpace = appendPlaceholder(out, "[链接]", maxChars, prevSpace);
                    continue;
                }
            }

            char ch = raw.charAt(i++);
            if (Character.isWhitespace(ch)) {
                if (!prevSpace && out.length() < maxChars) {
                    out.append(' ');
                    prevSpace = true;
                }
            } else {
                out.append(ch);
                prevSpace = false;
            }
        }
        int nextIdx = i;
        while (nextIdx < len && Character.isWhitespace(raw.charAt(nextIdx))) {
            nextIdx++;
        }
        int resultLen = out.length();
        while (resultLen > 0 && out.charAt(resultLen - 1) == ' ') {
            resultLen--;
        }
        return new CleanSlice(out.substring(0, resultLen), nextIdx, nextIdx < len);
    }

    private static boolean isValidDataUriHeaderSegment(String text, int start, int end) {
        for (int idx = start; idx < end; idx++) {
            char c = text.charAt(idx);
            if (Character.isWhitespace(c) || c == '"' || c == '\'' || c == ')') {
                return false;
            }
        }
        return true;
    }

    private static String safePrefix(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int cut = maxChars;
        if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return text.substring(0, cut);
    }

    private static String safeSuffix(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int start = text.length() - maxChars;
        if (start < text.length() && Character.isLowSurrogate(text.charAt(start))) {
            start++;
        }
        return text.substring(start);
    }

    private static String trimLeadingSpaces(String text) {
        int start = 0;
        int len = text.length();
        while (start < len && text.charAt(start) == ' ') {
            start++;
        }
        return start == 0 ? text : text.substring(start);
    }

    private static String trimTrailingSpaces(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == ' ') {
            end--;
        }
        return end == text.length() ? text : text.substring(0, end);
    }

    private record CleanSlice(String text, int nextIndex, boolean truncated) {
    }

    private static boolean appendPlaceholder(StringBuilder out, String marker, int maxChars, boolean prevSpace) {
        if (!prevSpace && out.length() < maxChars) {
            out.append(' ');
        }
        int remaining = maxChars - out.length();
        if (remaining <= 0) {
            return true;
        }
        if (marker.length() <= remaining) {
            out.append(marker);
            if (out.length() < maxChars) {
                out.append(' ');
                return true;
            }
            return false;
        }
        return prevSpace;
    }

    private static int scanNonWhitespaceEnd(String text, int start, int limit) {
        int end = start;
        while (end < limit && !Character.isWhitespace(text.charAt(end))
                && text.charAt(end) != '"' && text.charAt(end) != '\'' && text.charAt(end) != ')') {
            end++;
        }
        return end;
    }

    private static boolean startsWithIgnoreCase(String text, int offset, String prefix) {
        return text.regionMatches(true, offset, prefix, 0, prefix.length());
    }

    private void appendBounded(StringBuilder target, String text, int maxChars) {
        if (text == null || text.isEmpty() || target.length() >= maxChars) {
            return;
        }
        int remaining = maxChars - target.length();
        if (text.length() <= remaining) {
            target.append(text);
        } else {
            target.append(text, 0, remaining);
        }
    }

    private int computeCodeSignal(String text) {
        if (text.isEmpty()) {
            return 0;
        }
        int score = 0;
        if (CODE_FENCE_PATTERN.matcher(text).find()) {
            score += 40;
        }
        if (STACK_TRACE_PATTERN.matcher(text).find()) {
            score += 35;
        }
        if (CODE_KEYWORD_PATTERN.matcher(text).find()) {
            score += 25;
        }
        if (CODE_INTENT_CN_PATTERN.matcher(text).find()) {
            score += 25;
        }
        return Math.min(100, score);
    }

    private int computeReasoningSignal(String text) {
        if (text.isEmpty()) {
            return 0;
        }
        int score = 0;
        if (MATH_LATEX_PATTERN.matcher(text).find()) {
            score += 55;
        }
        if (REASONING_EN_PATTERN.matcher(text).find()) {
            score += 50;
        }
        return Math.min(100, score);
    }

    /** 线性估算中英文混合文本 Token 数（CJK 约 1.5 chars/token，其余约 4 chars/token）。 */
    static long estimateTextTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        int cjk = 0;
        int other = 0;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch >= 0x4E00 && ch <= 0x9FFF) {
                cjk++;
            } else {
                other++;
            }
        }
        return Math.max(1L, Math.round(cjk / 1.5D + other / 4.0D));
    }

    private static long computeChatReusablePrefixTokens(List<MessageSpan> spans, long toolsTokens) {
        long prefix = toolsTokens;
        if (spans.isEmpty()) {
            return prefix;
        }
        int splitIdx = spans.size() - 1;
        String lastRole = spans.get(splitIdx).role();
        if ("tool".equals(lastRole)) {
            while (splitIdx > 0 && "tool".equals(spans.get(splitIdx - 1).role())) {
                splitIdx--;
            }
            // 工具回调紧邻前一条 assistant 工具调用消息尚未在前序 prefill 中被缓存，一并归入本轮新输入。
            if (splitIdx > 0 && "assistant".equals(spans.get(splitIdx - 1).role())) {
                splitIdx--;
            }
        } else if ("user".equals(lastRole)) {
            while (splitIdx > 0 && "user".equals(spans.get(splitIdx - 1).role())) {
                splitIdx--;
            }
        }
        for (int i = 0; i < splitIdx; i++) {
            prefix += spans.get(i).tokens();
        }
        return prefix;
    }

    private static long computeResponsesReusablePrefixTokens(List<MessageSpan> spans,
                                                             long instructionsTokens,
                                                             long toolsTokens) {
        long prefix = instructionsTokens + toolsTokens;
        if (spans.isEmpty()) {
            return prefix;
        }
        int splitIdx = spans.size() - 1;
        String lastKind = spans.get(splitIdx).role();
        if ("function_call_output".equals(lastKind)) {
            while (splitIdx > 0 && "function_call_output".equals(spans.get(splitIdx - 1).role())) {
                splitIdx--;
            }
            // 支持单轮多工具并行调用及紧邻前置 reasoning 条目，整体归入本轮新输入。
            while (splitIdx > 0 && "function_call".equals(spans.get(splitIdx - 1).role())) {
                splitIdx--;
            }
            while (splitIdx > 0 && "reasoning".equals(spans.get(splitIdx - 1).role())) {
                splitIdx--;
            }
        } else if ("user".equals(lastKind)) {
            while (splitIdx > 0 && "user".equals(spans.get(splitIdx - 1).role())) {
                splitIdx--;
            }
        }
        for (int i = 0; i < splitIdx; i++) {
            prefix += spans.get(i).tokens();
        }
        return prefix;
    }

    private long estimateReasoningItemTokens(JSONObject item) {
        long tokens = 0L;
        Object summary = item.get("summary");
        if (summary instanceof String text) {
            tokens += estimateTextTokens(text);
        } else if (summary instanceof JSONArray parts) {
            for (Object partObj : parts) {
                if (partObj instanceof JSONObject part) {
                    tokens += estimateTextTokens(optionalStringOrNull(part, "text"));
                }
            }
        }
        Object content = item.get("content");
        if (content instanceof String text) {
            tokens += estimateTextTokens(text);
        } else if (content instanceof JSONArray parts) {
            for (Object partObj : parts) {
                if (partObj instanceof JSONObject part) {
                    tokens += estimateTextTokens(optionalStringOrNull(part, "text"));
                }
            }
        }
        return tokens;
    }

    /** 宽容提取 {@code prompt_cache_key}：缺失/null 视为未携带；非法或超长标记跳过粘性，不阻断转发。 */
    private KeyExtraction extractPromptCacheKey(JSONObject json) {
        Object raw = json.get("prompt_cache_key");
        if (raw == null) {
            return KeyExtraction.ABSENT;
        }
        if (!(raw instanceof String text)) {
            return KeyExtraction.INVALID;
        }
        String normalized = normalizeNativeSessionKey(text);
        return normalized == null ? KeyExtraction.INVALID : new KeyExtraction(normalized, false);
    }

    /**
     * 提取 Responses API 的 {@code previous_response_id}：
     * 缺省或 null 视为未携带；非字符串抛出 {@code 400 A000811}；空白/超长/含控制字符标记无效供上层按 {@code 400 A000815} 拦截。
     */
    private KeyExtraction extractPreviousResponseId(JSONObject json) {
        Object raw = json.get("previous_response_id");
        if (raw == null) {
            return KeyExtraction.ABSENT;
        }
        if (!(raw instanceof String text)) {
            throw new ClientException("参数 previous_response_id 必须为字符串",
                    LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID);
        }
        String normalized = normalizeNativeSessionKey(text);
        return normalized == null ? KeyExtraction.INVALID : new KeyExtraction(normalized, false);
    }

    /**
     * 统一归一化并校验原生会话键（{@code prompt_cache_key}、{@code previous_response_id} 与 Responses 响应 {@code id}）：
     * 先按原始长度上界快速拦截海量前后空白填充，再校验控制字符与去空白后的有效长度；非法返回 {@code null}。
     */
    public static String normalizeNativeSessionKey(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_RAW_NATIVE_SESSION_KEY_LENGTH) {
            return null;
        }
        if (containsControlChar(text)) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_NATIVE_SESSION_KEY_LENGTH) {
            return null;
        }
        return trimmed;
    }

    private static boolean containsControlChar(String text) {
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private record MessageSpan(String role, long tokens) {
    }

    private record KeyExtraction(String value, boolean invalid) {
        private static final KeyExtraction ABSENT = new KeyExtraction(null, false);
        private static final KeyExtraction INVALID = new KeyExtraction(null, true);
    }

    private record ToolInspection(
            int count,
            long estimatedTokens,
            boolean hasNonObjectOrMissingParameters,
            boolean hasMalformedToolDefinition) {
    }
}
