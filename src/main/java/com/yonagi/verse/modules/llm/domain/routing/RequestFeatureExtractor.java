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
 * 全量文本仅做线性长度累加估算 Token；全部正则表达式均预编译为不可变静态常量。</p>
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

    /** 单段特征扫描字符上限，兼顾准确性与亚毫秒延迟。 */
    private static final int MAX_SCAN_CHARS = 4_000;
    /** 单张多模态图片保守估算输入 Token 数。 */
    private static final long IMAGE_ESTIMATED_TOKENS = 1_024L;
    /** 单段多模态音频保守估算输入 Token 数。 */
    private static final long AUDIO_ESTIMATED_TOKENS = 512L;
    /** 仅扫描最近 N 条用户消息做文本复杂度分析。 */
    private static final int RECENT_USER_TURNS_FOR_SCAN = 3;

    private static final Pattern CODE_FENCE_PATTERN = Pattern.compile("```");
    private static final Pattern STACK_TRACE_PATTERN = Pattern.compile(
            "(Exception|Traceback|NullPointerException|StackOverflow|at\\s+[a-zA-Z0-9_.$]+\\(|Caused by:|TypeError|SyntaxError)");
    private static final Pattern CODE_KEYWORD_PATTERN = Pattern.compile(
            "\\b(public\\s+class|private\\s+final|function\\s+\\w+|async\\s+def|import\\s+[\\w.]+|SELECT\\s+.+\\s+FROM|CREATE\\s+TABLE|kubectl|Dockerfile|@Transactional|interface\\s+\\w+)\\b",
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
        boolean stream = Boolean.TRUE.equals(json.getBoolean("stream"));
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

        long tokenUnits = 0L;
        int turnCount = 0;
        int systemPromptLength = 0;
        StringBuilder systemScan = new StringBuilder();
        List<String> userTexts = new ArrayList<>();

        JSONArray messages = json.getJSONArray("messages");
        if (messages != null) {
            for (Object item : messages) {
                if (!(item instanceof JSONObject message)) {
                    continue;
                }
                messageKeys.addAll(message.keySet());
                String role = message.getString("role");
                if (role != null) {
                    messageRoles.add(role);
                }
                JSONArray toolCalls = message.getJSONArray("tool_calls");
                if (toolCalls != null && !toolCalls.isEmpty()) {
                    for (Object callObj : toolCalls) {
                        if (callObj instanceof JSONObject call) {
                            String id = call.getString("id");
                            if (id != null && !id.isBlank()) {
                                declaredToolCallIds.add(id);
                            }
                            JSONObject fn = call.getJSONObject("function");
                            if (fn != null) {
                                String args = fn.getString("arguments");
                                tokenUnits += estimateTextTokens(args);
                                if (!isValidJsonText(args)) {
                                    hasInvalidToolCallArgs = true;
                                }
                            }
                        }
                    }
                }
                if ("tool".equals(role)) {
                    hasToolRoleHistory = true;
                    String toolCallId = message.getString("tool_call_id");
                    if (toolCallId == null || !declaredToolCallIds.contains(toolCallId)) {
                        hasUnmatchedToolCallId = true;
                    }
                }

                Object content = message.get("content");
                if (content instanceof String text) {
                    tokenUnits += estimateTextTokens(text);
                    if (text.isEmpty() && (toolCalls == null || toolCalls.isEmpty())
                            && ("user".equals(role) || "assistant".equals(role))) {
                        hasEmptyNonToolContent = true;
                    }
                    if ("system".equals(role) || "developer".equals(role)) {
                        systemPromptLength += text.length();
                        appendBounded(systemScan, text);
                    } else if ("user".equals(role)) {
                        turnCount++;
                        userTexts.add(text);
                    }
                } else if (content instanceof JSONArray parts) {
                    hasMultimodal = true;
                    StringBuilder partText = new StringBuilder();
                    for (Object partObj : parts) {
                        if (!(partObj instanceof JSONObject part)) {
                            continue;
                        }
                        String type = part.getString("type");
                        if ("text".equals(type)) {
                            String text = part.getString("text");
                            if (text != null) {
                                tokenUnits += estimateTextTokens(text);
                                appendBounded(partText, text);
                            }
                        } else if ("image_url".equals(type) || "input_image".equals(type)) {
                            requiredTags.add(TAG_IMAGE_UNDERSTANDING);
                            tokenUnits += IMAGE_ESTIMATED_TOKENS;
                        } else if ("input_audio".equals(type) || "audio".equals(type)) {
                            requiredTags.add(TAG_AUDIO_INPUT);
                            tokenUnits += AUDIO_ESTIMATED_TOKENS;
                        }
                    }
                    if ("system".equals(role) || "developer".equals(role)) {
                        systemPromptLength += partText.length();
                        appendBounded(systemScan, partText.toString());
                    } else if ("user".equals(role)) {
                        turnCount++;
                        userTexts.add(partText.toString());
                    }
                } else if (content != null) {
                    hasMultimodal = true;
                }
            }
        }

        ToolInspection tools = inspectTools(json.getJSONArray("tools"), requiredTags);
        tokenUnits += tools.estimatedTokens();
        RequestProfile.ToolChoiceKind toolChoiceKind = classifyToolChoice(json.get("tool_choice"));

        JSONObject responseFormat = json.getJSONObject("response_format");
        if (responseFormat != null) {
            String formatType = responseFormat.getString("type");
            if ("json_object".equals(formatType) || "json_schema".equals(formatType)) {
                requiredTags.add(TAG_STRUCTURED_OUTPUT);
            }
        }

        boolean explicitReasoning = isHighOrMediumEffort(json.getString("reasoning_effort"));
        boolean hasNonStringOrArrayStop = json.containsKey("stop")
                && json.get("stop") != null
                && !(json.get("stop") instanceof String)
                && !(json.get("stop") instanceof JSONArray);

        String scanSample = buildScanSample(systemScan.toString(), userTexts);
        int codeSignal = computeCodeSignal(scanSample);
        int reasoningSignal = computeReasoningSignal(scanSample);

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
                tools.hasMissingParameters(),
                hasNonStringOrArrayStop,
                hasToolRoleHistory,
                hasUnmatchedToolCallId,
                Collections.unmodifiableSet(requiredTags),
                Math.max(1L, tokenUnits),
                requestedMaxOutput,
                turnCount,
                systemPromptLength,
                tools.count(),
                codeSignal,
                reasoningSignal,
                explicitReasoning
        );
    }

    private RequestProfile extractResponses(JSONObject json, boolean stream,
                                            Set<String> topLevelKeys, Long requestedMaxOutput) {
        Set<String> requiredTags = new LinkedHashSet<>();
        boolean hasMultimodal = false;
        boolean hasToolRoleHistory = false;
        long tokenUnits = 0L;
        int turnCount = 0;
        int systemPromptLength = 0;
        StringBuilder systemScan = new StringBuilder();
        List<String> userTexts = new ArrayList<>();

        String instructions = json.getString("instructions");
        if (instructions != null && !instructions.isEmpty()) {
            systemPromptLength = instructions.length();
            tokenUnits += estimateTextTokens(instructions);
            appendBounded(systemScan, instructions);
        }

        Object input = json.get("input");
        if (input instanceof String text) {
            tokenUnits += estimateTextTokens(text);
            turnCount = 1;
            userTexts.add(text);
        } else if (input instanceof JSONArray items) {
            for (Object itemObj : items) {
                if (itemObj instanceof String text) {
                    tokenUnits += estimateTextTokens(text);
                    turnCount++;
                    userTexts.add(text);
                    continue;
                }
                if (!(itemObj instanceof JSONObject item)) {
                    continue;
                }
                String itemType = item.getString("type");
                if ("function_call_output".equals(itemType)) {
                    hasToolRoleHistory = true;
                    tokenUnits += estimateTextTokens(item.getString("output"));
                    continue;
                }
                String role = item.getString("role");
                Object content = item.get("content");
                if (content instanceof String text) {
                    tokenUnits += estimateTextTokens(text);
                    if ("system".equals(role) || "developer".equals(role)) {
                        systemPromptLength += text.length();
                        appendBounded(systemScan, text);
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
                        String partType = part.getString("type");
                        if ("input_text".equals(partType) || "text".equals(partType) || "output_text".equals(partType)) {
                            String text = part.getString("text");
                            if (text != null) {
                                tokenUnits += estimateTextTokens(text);
                                appendBounded(partText, text);
                            }
                        } else if ("input_image".equals(partType) || "image_url".equals(partType)) {
                            hasMultimodal = true;
                            requiredTags.add(TAG_IMAGE_UNDERSTANDING);
                            tokenUnits += IMAGE_ESTIMATED_TOKENS;
                        } else if ("input_audio".equals(partType) || "audio".equals(partType)) {
                            hasMultimodal = true;
                            requiredTags.add(TAG_AUDIO_INPUT);
                            tokenUnits += AUDIO_ESTIMATED_TOKENS;
                        }
                    }
                    if ("system".equals(role) || "developer".equals(role)) {
                        systemPromptLength += partText.length();
                        appendBounded(systemScan, partText.toString());
                    } else if (role == null || "user".equals(role)) {
                        turnCount++;
                        userTexts.add(partText.toString());
                    }
                }
            }
        }

        ToolInspection tools = inspectTools(json.getJSONArray("tools"), requiredTags);
        tokenUnits += tools.estimatedTokens();
        RequestProfile.ToolChoiceKind toolChoiceKind = classifyToolChoice(json.get("tool_choice"));

        JSONObject textObj = json.getJSONObject("text");
        if (textObj != null) {
            JSONObject format = textObj.getJSONObject("format");
            if (format != null) {
                String formatType = format.getString("type");
                if ("json_object".equals(formatType) || "json_schema".equals(formatType)) {
                    requiredTags.add(TAG_STRUCTURED_OUTPUT);
                }
            }
        }

        JSONObject reasoningObj = json.getJSONObject("reasoning");
        boolean explicitReasoning = reasoningObj != null && isHighOrMediumEffort(reasoningObj.getString("effort"));

        String scanSample = buildScanSample(systemScan.toString(), userTexts);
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
                tools.hasMissingParameters(),
                false,
                hasToolRoleHistory,
                false,
                Collections.unmodifiableSet(requiredTags),
                Math.max(1L, tokenUnits),
                requestedMaxOutput,
                turnCount,
                systemPromptLength,
                tools.count(),
                codeSignal,
                reasoningSignal,
                explicitReasoning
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
            return new ToolInspection(0, 0L, false);
        }
        requiredTags.add(TAG_TOOL_CALLING);
        boolean missingParams = false;
        long tokens = estimateTextTokens(tools.toJSONString());
        for (Object item : tools) {
            if (item instanceof JSONObject tool) {
                JSONObject fn = tool.getJSONObject("function");
                if (fn != null && fn.get("parameters") == null) {
                    missingParams = true;
                }
            }
        }
        return new ToolInspection(tools.size(), tokens, missingParams);
    }

    private RequestProfile.ToolChoiceKind classifyToolChoice(Object raw) {
        if (raw == null) {
            return RequestProfile.ToolChoiceKind.ABSENT;
        }
        if (raw instanceof String value) {
            return switch (value.trim().toLowerCase(Locale.ROOT)) {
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
        StringBuilder sb = new StringBuilder();
        appendBounded(sb, systemText);
        if (!userTexts.isEmpty()) {
            int startIdx = Math.max(0, userTexts.size() - RECENT_USER_TURNS_FOR_SCAN);
            for (int i = startIdx; i < userTexts.size(); i++) {
                if (sb.length() >= MAX_SCAN_CHARS) {
                    break;
                }
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                appendBounded(sb, userTexts.get(i));
            }
        }
        return sb.toString();
    }

    private void appendBounded(StringBuilder target, String text) {
        if (text == null || text.isEmpty() || target.length() >= MAX_SCAN_CHARS) {
            return;
        }
        int remaining = MAX_SCAN_CHARS - target.length();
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

    private record ToolInspection(int count, long estimatedTokens, boolean hasMissingParameters) {
    }
}
