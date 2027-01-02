package com.yonagi.verse.modules.llm.domain.routing;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;

import java.util.Set;

/**
 * 上游协议适配器真实字段与能力兼容矩阵（单一权威来源）。
 *
 * <p>与 {@code AnthropicChatAdapter}、{@code GeminiChatAdapter}、{@code BedrockChatAdapter}、
 * {@code OllamaChatAdapter}、{@code AzureChatAdapter}、{@code AzureJsonOperationAdapter} 及
 * {@code OpenAiCompatibleAdapter} 的真实前置条件保持 1:1 严格一致，避免路由命中后在适配器内抛出
 * {@code A000807 CAPABILITY_UNSUPPORTED} 中断故障转移。</p>
 */
public final class ProtocolFeatureCompatibility {

    private static final Set<String> ANTHROPIC_TOP_KEYS = Set.of(
            "model", "messages", "temperature", "top_p", "max_tokens",
            "stream", "tools", "tool_choice", "stop");
    private static final Set<String> GEMINI_TOP_KEYS = Set.of(
            "model", "messages", "temperature", "top_p", "max_tokens",
            "stream", "tools", "stop");
    private static final Set<String> BEDROCK_TOP_KEYS = Set.of(
            "model", "messages", "temperature", "top_p", "max_tokens",
            "stop", "tools", "tool_choice", "stream");
    private static final Set<String> OLLAMA_TOP_KEYS = Set.of(
            "model", "messages", "temperature", "top_p", "max_tokens",
            "stream", "stop");
    /** 智能路由在转发前会按目标协议/供应商白名单自动剥离的顶层字段集合（不影响固定模型直调适配器白名单）。 */
    public static final Set<String> AUTO_STRIPPABLE_TOP_KEYS = Set.of("prompt_cache_key");

    private static final Set<String> NATIVE_ROLES = Set.of("system", "developer", "user", "assistant", "tool");
    private static final Set<String> NATIVE_MSG_KEYS = Set.of("role", "content", "tool_calls", "tool_call_id");
    private static final Set<String> OLLAMA_MSG_KEYS = Set.of("role", "content");

    private ProtocolFeatureCompatibility() {
    }

    /**
     * 检查候选协议与供应商配置是否完全兼容当前请求特征；不兼容时返回可读原因码，兼容返回 {@code null}。
     *
     * @param protocol         候选上游协议
     * @param providerSettings 候选供应商配置 JSON（可空）
     * @param profile          请求特征快照
     * @return 不兼容原因说明（兼容时返回 {@code null}）
     */
    public static String incompatibilityReason(UpstreamProtocol protocol,
                                               String providerSettings,
                                               RequestProfile profile) {
        if (protocol == null || profile == null) {
            return "PROTOCOL_MISSING";
        }
        if (profile.operation() == ModelOperation.RESPONSES) {
            if (protocol != UpstreamProtocol.OPENAI_COMPAT && protocol != UpstreamProtocol.AZURE_OPENAI_V1) {
                return "RESPONSES_PROTOCOL_UNSUPPORTED";
            }
            return null;
        }
        return switch (protocol) {
            case OPENAI_COMPAT -> null;
            case AZURE_OPENAI_V1 -> checkAzureV1(profile);
            case AZURE_OPENAI_DEPLOYMENT -> checkAzureDeploymentSettings(providerSettings, profile);
            case ANTHROPIC_MESSAGES -> checkAnthropic(profile);
            case GEMINI_GENERATE_CONTENT -> checkGemini(profile);
            case BEDROCK_CONVERSE -> checkBedrock(providerSettings, profile);
            case OLLAMA_NATIVE -> checkOllama(profile);
            case OPENROUTER_RERANK -> "CHAT_PROTOCOL_UNSUPPORTED";
        };
    }

    private static String checkAzureV1(RequestProfile profile) {
        if (profile.chatProtocolFacts().messagesMissingOrNull()) {
            return "AZURE_MESSAGES_MISSING";
        }
        return null;
    }

    private static String checkAzureDeploymentSettings(String providerSettings, RequestProfile profile) {
        JSONObject settings = parseSettings(providerSettings);
        if (settings == null || isBlank(settings.getString("deployment"))
                || isBlank(settings.getString("apiVersion"))) {
            return "AZURE_DEPLOYMENT_SETTINGS_INCOMPLETE";
        }
        if (profile.chatProtocolFacts().messagesMissingOrNull()) {
            return "AZURE_MESSAGES_MISSING";
        }
        return null;
    }

    private static String checkAnthropic(RequestProfile profile) {
        RequestProfile.ChatProtocolFacts facts = profile.chatProtocolFacts();
        if (!containsOnlyAllowedTopKeys(ANTHROPIC_TOP_KEYS, profile.topLevelKeys())) {
            return "ANTHROPIC_UNSUPPORTED_FIELDS";
        }
        if (profile.hasMultimodalContent() || facts.hasNonStringContent()) {
            return "ANTHROPIC_MULTIMODAL_UNSUPPORTED";
        }
        if (facts.messagesMissingOrNull()
                || facts.hasNonObjectMessage()
                || facts.hasMissingMessageRole()
                || !NATIVE_ROLES.containsAll(profile.messageRoles())
                || !NATIVE_MSG_KEYS.containsAll(profile.messageKeys())
                || facts.hasRoleDisallowedMessageKeys()) {
            return "ANTHROPIC_MESSAGE_SHAPE_UNSUPPORTED";
        }
        if (facts.hasMissingOrNullRequiredContent() || facts.hasEmptyContentWithToolCalls()) {
            return "ANTHROPIC_CONTENT_UNSUPPORTED";
        }
        if (facts.hasMalformedToolDefinition()
                || facts.hasMalformedToolCall()
                || profile.hasInvalidToolCallArguments()) {
            return "ANTHROPIC_INVALID_TOOL_ARGUMENTS";
        }
        if (profile.toolChoiceKind() == RequestProfile.ToolChoiceKind.SPECIFIC_OBJECT
                || profile.toolChoiceKind() == RequestProfile.ToolChoiceKind.OTHER) {
            return "ANTHROPIC_TOOL_CHOICE_UNSUPPORTED";
        }
        if (facts.hasUnsupportedNumericParams()) {
            return "ANTHROPIC_NUMERIC_PARAM_UNSUPPORTED";
        }
        return null;
    }

    private static String checkGemini(RequestProfile profile) {
        RequestProfile.ChatProtocolFacts facts = profile.chatProtocolFacts();
        if (!containsOnlyAllowedTopKeys(GEMINI_TOP_KEYS, profile.topLevelKeys())) {
            return "GEMINI_UNSUPPORTED_FIELDS";
        }
        if (profile.hasMultimodalContent() || facts.hasNonStringContent()) {
            return "GEMINI_MULTIMODAL_UNSUPPORTED";
        }
        if (profile.hasEmptyNonToolMessageContent()
                || facts.hasEmptyContentWithToolCalls()
                || facts.hasMissingOrNullRequiredContent()
                || facts.hasEmptyAssistantBlocks()) {
            return "GEMINI_EMPTY_CONTENT_UNSUPPORTED";
        }
        if (facts.messagesMissingOrNull()
                || facts.hasNonObjectMessage()
                || facts.hasMissingMessageRole()
                || !NATIVE_ROLES.containsAll(profile.messageRoles())
                || !NATIVE_MSG_KEYS.containsAll(profile.messageKeys())
                || facts.hasRoleDisallowedMessageKeys()) {
            return "GEMINI_MESSAGE_SHAPE_UNSUPPORTED";
        }
        if (facts.hasMalformedToolDefinition()
                || facts.hasMalformedToolCall()
                || profile.hasInvalidToolCallArguments()
                || profile.hasUnmatchedToolCallId()) {
            return "GEMINI_TOOL_HISTORY_UNSUPPORTED";
        }
        if (profile.toolChoiceKind() != RequestProfile.ToolChoiceKind.ABSENT) {
            return "GEMINI_TOOL_CHOICE_UNSUPPORTED";
        }
        return null;
    }

    private static String checkBedrock(String providerSettings, RequestProfile profile) {
        RequestProfile.ChatProtocolFacts facts = profile.chatProtocolFacts();
        JSONObject settings = parseSettings(providerSettings);
        if (settings == null || isBlank(settings.getString("region"))) {
            return "BEDROCK_REGION_MISSING";
        }
        if (!containsOnlyAllowedTopKeys(BEDROCK_TOP_KEYS, profile.topLevelKeys())) {
            return "BEDROCK_UNSUPPORTED_FIELDS";
        }
        if (profile.hasMultimodalContent() || facts.hasNonStringContent()) {
            return "BEDROCK_MULTIMODAL_UNSUPPORTED";
        }
        if (facts.messagesMissingOrNull()
                || facts.messagesEmpty()
                || facts.hasNonObjectMessage()
                || facts.hasMissingMessageRole()
                || !NATIVE_ROLES.containsAll(profile.messageRoles())
                || !NATIVE_MSG_KEYS.containsAll(profile.messageKeys())
                || facts.hasRoleDisallowedMessageKeys()
                || facts.hasMissingOrNullRequiredContent()
                || facts.hasEmptyAssistantBlocks()) {
            return "BEDROCK_MESSAGE_SHAPE_UNSUPPORTED";
        }
        if (facts.hasMalformedToolDefinition()
                || facts.hasMalformedToolCall()
                || profile.hasInvalidToolCallArguments()
                || profile.hasMissingToolParameters()
                || facts.hasNonObjectOrMissingToolParameters()) {
            return "BEDROCK_TOOL_SCHEMA_UNSUPPORTED";
        }
        if (profile.hasNonStringOrArrayStop()) {
            return "BEDROCK_STOP_FORMAT_UNSUPPORTED";
        }
        if (profile.toolChoiceKind() != RequestProfile.ToolChoiceKind.ABSENT
                && profile.toolChoiceKind() != RequestProfile.ToolChoiceKind.AUTO) {
            return "BEDROCK_TOOL_CHOICE_UNSUPPORTED";
        }
        if (facts.hasUnsupportedNumericParams()) {
            return "BEDROCK_NUMERIC_PARAM_UNSUPPORTED";
        }
        return null;
    }

    private static String checkOllama(RequestProfile profile) {
        RequestProfile.ChatProtocolFacts facts = profile.chatProtocolFacts();
        if (!containsOnlyAllowedTopKeys(OLLAMA_TOP_KEYS, profile.topLevelKeys())) {
            return "OLLAMA_UNSUPPORTED_FIELDS";
        }
        if (profile.hasMultimodalContent() || facts.hasNonStringContent()
                || profile.toolCount() > 0 || profile.hasToolRoleHistory()) {
            return "OLLAMA_TOOLS_OR_MULTIMODAL_UNSUPPORTED";
        }
        if (facts.messagesMissingOrNull()
                || facts.hasNonObjectMessage()
                || !OLLAMA_MSG_KEYS.containsAll(profile.messageKeys())
                || facts.hasMissingOrNullRequiredContent()) {
            return "OLLAMA_MESSAGE_SHAPE_UNSUPPORTED";
        }
        return null;
    }

    private static boolean containsOnlyAllowedTopKeys(Set<String> allowedKeys, Set<String> actualTopKeys) {
        for (String key : actualTopKeys) {
            if (!allowedKeys.contains(key) && !AUTO_STRIPPABLE_TOP_KEYS.contains(key)) {
                return false;
            }
        }
        return true;
    }

    private static JSONObject parseSettings(String json) {
        if (isBlank(json)) {
            return null;
        }
        try {
            return JSON.parseObject(json);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
