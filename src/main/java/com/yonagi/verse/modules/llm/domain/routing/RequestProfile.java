package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.llm.api.ModelOperation;

import java.util.Set;

/**
 * 从 Chat Completions 或 Responses 请求体提取的不可变结构特征快照。
 *
 * @param operation                     客户端操作（CHAT_COMPLETIONS / RESPONSES）
 * @param stream                        是否流式请求
 * @param topLevelKeys                  请求体实际出现的全部顶层 JSON 键
 * @param messageKeys                   消息对象实际出现的全部键集合（Chat 模式）
 * @param messageRoles                  消息角色集合（Chat 模式）
 * @param toolChoiceKind                {@code tool_choice} 形态分类
 * @param hasMultimodalContent          是否包含非纯文本的多模态内容块（图像/音频等）
 * @param hasEmptyNonToolMessageContent 是否存在无 {@code tool_calls} 且 {@code content} 为空串的消息
 * @param hasInvalidToolCallArguments   是否存在非合法 JSON 的 {@code tool_calls[].function.arguments}
 * @param hasMissingToolParameters      是否存在缺少 {@code parameters} 的工具定义
 * @param hasNonStringOrArrayStop       {@code stop} 字段是否存在且既非字符串也非数组
 * @param hasToolRoleHistory            是否包含 {@code role=tool} 或 {@code function_call_output} 历史
 * @param hasUnmatchedToolCallId        是否存在未在先前助手消息中声明的 {@code tool_call_id}
 * @param requiredTags                  请求强制要求的能力标签集合（如 {@code tool-calling}、{@code image-understanding}）
 * @param estimatedInputTokens          估算输入 Token 总量
 * @param requestedMaxOutputTokens      请求显式指定的输出 Token 上限（可空，已归一化 Chat 与 Responses 字段）
 * @param turnCount                     对话轮数（用户消息/输入条目数）
 * @param systemPromptLength            系统指令字符长度
 * @param toolCount                     工具定义数量
 * @param codeSignalScore               代码/调试特征分（0~100）
 * @param reasoningSignalScore          推理/数学/架构特征分（0~100）
 * @param explicitReasoningEffort       是否显式请求了中/高强度推理（{@code reasoning_effort} / {@code reasoning.effort}）
 * @param chatProtocolFacts             Chat 原生协议适配器 1:1 前置兼容事实集合
 * @param semanticText                  净化后供本地语义向量编码的短文本切片（严禁输出至日志）
 * @param reusablePrefixTokens          可复用历史前缀估算 Token 数（钳位在 {@code [0, estimatedInputTokens]}）
 * @param promptCacheKey                宽容提取的有效 {@code prompt_cache_key}（可空，严禁输出至日志）
 * @param hasInvalidPromptCacheKey      请求是否携带非法或超长 {@code prompt_cache_key}（仅跳过粘性不阻断转发）
 * @param previousResponseId            Responses API 合法 {@code previous_response_id}（可空，严禁输出至日志）
 * @param hasInvalidPreviousResponseId  Responses API 是否携带空白/超长/含控制字符的 {@code previous_response_id}
 */
public record RequestProfile(
        /** 客户端操作。 */
        ModelOperation operation,
        /** 是否流式请求。 */
        boolean stream,
        /** 请求体顶层 JSON 键集合。 */
        Set<String> topLevelKeys,
        /** 消息对象实际键集合。 */
        Set<String> messageKeys,
        /** 消息角色集合。 */
        Set<String> messageRoles,
        /** tool_choice 形态。 */
        ToolChoiceKind toolChoiceKind,
        /** 是否包含多模态内容块。 */
        boolean hasMultimodalContent,
        /** 是否存在无 tool_calls 的空字符串消息正文。 */
        boolean hasEmptyNonToolMessageContent,
        /** 是否存在非合法 JSON 的 tool_calls 参数。 */
        boolean hasInvalidToolCallArguments,
        /** 是否存在缺少 parameters 的工具定义。 */
        boolean hasMissingToolParameters,
        /** stop 字段是否既非字符串也非数组。 */
        boolean hasNonStringOrArrayStop,
        /** 是否包含工具回调历史。 */
        boolean hasToolRoleHistory,
        /** 是否存在未匹配前文声明的 tool_call_id。 */
        boolean hasUnmatchedToolCallId,
        /** 强制要求的能力标签集合。 */
        Set<String> requiredTags,
        /** 估算输入 Token 数。 */
        long estimatedInputTokens,
        /** 显式请求的输出 Token 上限（可空）。 */
        Long requestedMaxOutputTokens,
        /** 对话轮数。 */
        int turnCount,
        /** 系统指令字符数。 */
        int systemPromptLength,
        /** 工具定义数量。 */
        int toolCount,
        /** 代码与调试特征分（0~100）。 */
        int codeSignalScore,
        /** 深度推理特征分（0~100）。 */
        int reasoningSignalScore,
        /** 是否显式请求中/高推理力度。 */
        boolean explicitReasoningEffort,
        /** Chat 原生协议适配器 1:1 前置兼容事实集合。 */
        ChatProtocolFacts chatProtocolFacts,
        /** 净化后供本地语义向量编码的短文本切片（最多 2000 字符，严禁出现在 {@link #toString()} 中）。 */
        String semanticText,
        /** 可复用历史前缀估算 Token 数（工具定义与本轮新增输入之前的前缀消息总和）。 */
        long reusablePrefixTokens,
        /** 宽容提取后的合法 {@code prompt_cache_key}（可空，严禁出现在 {@link #toString()} 中）。 */
        String promptCacheKey,
        /** 请求体是否包含非空但格式不合法或超长的 {@code prompt_cache_key}。 */
        boolean hasInvalidPromptCacheKey,
        /** Responses API 提取的合法 {@code previous_response_id}（可空，严禁出现在 {@link #toString()} 中）。 */
        String previousResponseId,
        /** Responses API 是否包含空白、超长或含控制字符的 {@code previous_response_id}。 */
        boolean hasInvalidPreviousResponseId
) {

    public RequestProfile {
        if (chatProtocolFacts == null) {
            chatProtocolFacts = ChatProtocolFacts.EMPTY;
        }
        if (semanticText == null) {
            semanticText = "";
        }
        long upperBound = Math.max(0L, estimatedInputTokens);
        reusablePrefixTokens = Math.max(0L, Math.min(reusablePrefixTokens, upperBound));
    }

    /** 兼容既有 24 参构造器（动态前缀与原生会话键默认空值）。 */
    public RequestProfile(
            ModelOperation operation,
            boolean stream,
            Set<String> topLevelKeys,
            Set<String> messageKeys,
            Set<String> messageRoles,
            ToolChoiceKind toolChoiceKind,
            boolean hasMultimodalContent,
            boolean hasEmptyNonToolMessageContent,
            boolean hasInvalidToolCallArguments,
            boolean hasMissingToolParameters,
            boolean hasNonStringOrArrayStop,
            boolean hasToolRoleHistory,
            boolean hasUnmatchedToolCallId,
            Set<String> requiredTags,
            long estimatedInputTokens,
            Long requestedMaxOutputTokens,
            int turnCount,
            int systemPromptLength,
            int toolCount,
            int codeSignalScore,
            int reasoningSignalScore,
            boolean explicitReasoningEffort,
            ChatProtocolFacts chatProtocolFacts,
            String semanticText) {
        this(operation, stream, topLevelKeys, messageKeys, messageRoles, toolChoiceKind,
                hasMultimodalContent, hasEmptyNonToolMessageContent, hasInvalidToolCallArguments,
                hasMissingToolParameters, hasNonStringOrArrayStop, hasToolRoleHistory,
                hasUnmatchedToolCallId, requiredTags, estimatedInputTokens, requestedMaxOutputTokens,
                turnCount, systemPromptLength, toolCount, codeSignalScore, reasoningSignalScore,
                explicitReasoningEffort, chatProtocolFacts, semanticText, 0L, null, false, null, false);
    }

    /** 兼容既有 23 参构造器（{@code semanticText} 默认空串）。 */
    public RequestProfile(
            ModelOperation operation,
            boolean stream,
            Set<String> topLevelKeys,
            Set<String> messageKeys,
            Set<String> messageRoles,
            ToolChoiceKind toolChoiceKind,
            boolean hasMultimodalContent,
            boolean hasEmptyNonToolMessageContent,
            boolean hasInvalidToolCallArguments,
            boolean hasMissingToolParameters,
            boolean hasNonStringOrArrayStop,
            boolean hasToolRoleHistory,
            boolean hasUnmatchedToolCallId,
            Set<String> requiredTags,
            long estimatedInputTokens,
            Long requestedMaxOutputTokens,
            int turnCount,
            int systemPromptLength,
            int toolCount,
            int codeSignalScore,
            int reasoningSignalScore,
            boolean explicitReasoningEffort,
            ChatProtocolFacts chatProtocolFacts) {
        this(operation, stream, topLevelKeys, messageKeys, messageRoles, toolChoiceKind,
                hasMultimodalContent, hasEmptyNonToolMessageContent, hasInvalidToolCallArguments,
                hasMissingToolParameters, hasNonStringOrArrayStop, hasToolRoleHistory,
                hasUnmatchedToolCallId, requiredTags, estimatedInputTokens, requestedMaxOutputTokens,
                turnCount, systemPromptLength, toolCount, codeSignalScore, reasoningSignalScore,
                explicitReasoningEffort, chatProtocolFacts, "", 0L, null, false, null, false);
    }

    /**
     * 显式屏蔽 {@code semanticText}、{@code promptCacheKey} 与 {@code previousResponseId} 原文，
     * 仅输出长度或存在性，防止日志与异常堆栈泄露敏感信息（INV-06）。
     */
    @Override
    public String toString() {
        return "RequestProfile["
                + "operation=" + operation
                + ", stream=" + stream
                + ", estimatedInputTokens=" + estimatedInputTokens
                + ", reusablePrefixTokens=" + reusablePrefixTokens
                + ", turnCount=" + turnCount
                + ", toolCount=" + toolCount
                + ", requiredTags=" + requiredTags
                + ", codeSignalScore=" + codeSignalScore
                + ", reasoningSignalScore=" + reasoningSignalScore
                + ", explicitReasoningEffort=" + explicitReasoningEffort
                + ", hasPromptCacheKey=" + (promptCacheKey != null)
                + ", hasPreviousResponseId=" + (previousResponseId != null)
                + ", semanticTextLength=" + semanticText.length()
                + ']';
    }

    /** {@code tool_choice} 字段形态分类（与原生适配器严格区分大小写与显式 null）。 */
    public enum ToolChoiceKind {
        /** 请求体未包含 {@code tool_choice} 键。 */
        ABSENT,
        /** 精确小写字符串 {@code "auto"}。 */
        AUTO,
        /** 精确小写字符串 {@code "none"}。 */
        NONE,
        /** 精确小写字符串 {@code "required"}。 */
        REQUIRED,
        /** 指定具体工具的对象形态，如 {@code {"type":"function","function":{"name":"..."}}}。 */
        SPECIFIC_OBJECT,
        /** 其他非标准形态（包含显式 {@code null}、非精确小写如 {@code "AUTO"} 等）。 */
        OTHER
    }

    /**
     * Chat Completions 原生协议适配器的 1:1 结构兼容事实集合。
     */
    public record ChatProtocolFacts(
            /** {@code messages} 键缺失或值为 {@code null}。 */
            boolean messagesMissingOrNull,
            /** {@code messages} 为空数组 {@code []}。 */
            boolean messagesEmpty,
            /** {@code messages} 中存在非 JSON 对象元素。 */
            boolean hasNonObjectMessage,
            /** 存在缺少 {@code role} 或 {@code role} 非字符串的消息。 */
            boolean hasMissingMessageRole,
            /** 存在违反角色级字段白名单的消息（如 user 带 tool_calls、assistant 带 tool_call_id）。 */
            boolean hasRoleDisallowedMessageKeys,
            /** 存在必填文本正文消息缺失 {@code content} 或 {@code content == null}。 */
            boolean hasMissingOrNullRequiredContent,
            /** 存在 {@code assistant} 消息同时带 {@code tool_calls} 与空字符串 {@code content: ""}。 */
            boolean hasEmptyContentWithToolCalls,
            /** 存在 {@code assistant} 消息带空 {@code tool_calls: []} 且 {@code content == null}。 */
            boolean hasEmptyAssistantBlocks,
            /** 存在 {@code tools} 元素非对象、{@code type != "function"} 或缺少 {@code function} 对象。 */
            boolean hasMalformedToolDefinition,
            /** 存在 {@code tool_calls} 元素非对象、{@code type != "function"} 或缺少 {@code function} 对象。 */
            boolean hasMalformedToolCall,
            /** 存在 {@code tools[].function.parameters} 缺失或非 JSON 对象。 */
            boolean hasNonObjectOrMissingToolParameters,
            /** 存在非字符串的消息正文格式（如数组形态 content，原生适配器不支持但纯文本数组不视为多模态复杂度）。 */
            boolean hasNonStringContent,
            /** 存在超出原生适配器数值类型或范围限制的参数（如 {@code max_tokens > Integer.MAX_VALUE} 或非数值采样参数）。 */
            boolean hasUnsupportedNumericParams
    ) {
        /** 无异常事实的默认空快照（用于 Responses 模式或单测构造）。 */
        public static final ChatProtocolFacts EMPTY = new ChatProtocolFacts(
                false, false, false, false, false, false, false, false, false, false, false, false, false);
    }
}
