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
 * {@code OpenAiCompatibleAdapter} 的字段白名单保持严格一致，避免路由命中后在适配器内抛出
 * {@code A000807 CAPABILITY_UNSUPPORTED}。</p>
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
            case OPENAI_COMPAT, AZURE_OPENAI_V1 -> null;
            case AZURE_OPENAI_DEPLOYMENT -> checkAzureDeploymentSettings(providerSettings);
            case ANTHROPIC_MESSAGES -> checkAnthropic(profile);
            case GEMINI_GENERATE_CONTENT -> checkGemini(profile);
            case BEDROCK_CONVERSE -> checkBedrock(providerSettings, profile);
            case OLLAMA_NATIVE -> checkOllama(profile);
            case OPENROUTER_RERANK -> "CHAT_PROTOCOL_UNSUPPORTED";
        };
    }

    private static String checkAzureDeploymentSettings(String providerSettings) {
        JSONObject settings = parseSettings(providerSettings);
        if (settings == null || isBlank(settings.getString("deployment"))
                || isBlank(settings.getString("apiVersion"))) {
            return "AZURE_DEPLOYMENT_SETTINGS_INCOMPLETE";
        }
        return null;
    }

    private static String checkAnthropic(RequestProfile profile) {
        if (!ANTHROPIC_TOP_KEYS.containsAll(profile.topLevelKeys())) {
            return "ANTHROPIC_UNSUPPORTED_FIELDS";
        }
        if (profile.hasMultimodalContent()) {
            return "ANTHROPIC_MULTIMODAL_UNSUPPORTED";
        }
        if (!NATIVE_ROLES.containsAll(profile.messageRoles())
                || !NATIVE_MSG_KEYS.containsAll(profile.messageKeys())) {
            return "ANTHROPIC_MESSAGE_SHAPE_UNSUPPORTED";
        }
        if (profile.hasInvalidToolCallArguments()) {
            return "ANTHROPIC_INVALID_TOOL_ARGUMENTS";
        }
        if (profile.toolChoiceKind() == RequestProfile.ToolChoiceKind.SPECIFIC_OBJECT
                || profile.toolChoiceKind() == RequestProfile.ToolChoiceKind.OTHER) {
            return "ANTHROPIC_TOOL_CHOICE_UNSUPPORTED";
        }
        return null;
    }

    private static String checkGemini(RequestProfile profile) {
        if (!GEMINI_TOP_KEYS.containsAll(profile.topLevelKeys())) {
            return "GEMINI_UNSUPPORTED_FIELDS";
        }
        if (profile.hasMultimodalContent()) {
            return "GEMINI_MULTIMODAL_UNSUPPORTED";
        }
        if (profile.hasEmptyNonToolMessageContent()) {
            return "GEMINI_EMPTY_CONTENT_UNSUPPORTED";
        }
        if (!NATIVE_ROLES.containsAll(profile.messageRoles())
                || !NATIVE_MSG_KEYS.containsAll(profile.messageKeys())) {
            return "GEMINI_MESSAGE_SHAPE_UNSUPPORTED";
        }
        if (profile.hasInvalidToolCallArguments() || profile.hasUnmatchedToolCallId()) {
            return "GEMINI_TOOL_HISTORY_UNSUPPORTED";
        }
        if (profile.toolChoiceKind() != RequestProfile.ToolChoiceKind.ABSENT) {
            return "GEMINI_TOOL_CHOICE_UNSUPPORTED";
        }
        return null;
    }

    private static String checkBedrock(String providerSettings, RequestProfile profile) {
        JSONObject settings = parseSettings(providerSettings);
        if (settings == null || isBlank(settings.getString("region"))) {
            return "BEDROCK_REGION_MISSING";
        }
        if (!BEDROCK_TOP_KEYS.containsAll(profile.topLevelKeys())) {
            return "BEDROCK_UNSUPPORTED_FIELDS";
        }
        if (profile.hasMultimodalContent()) {
            return "BEDROCK_MULTIMODAL_UNSUPPORTED";
        }
        if (!NATIVE_ROLES.containsAll(profile.messageRoles())
                || !NATIVE_MSG_KEYS.containsAll(profile.messageKeys())) {
            return "BEDROCK_MESSAGE_SHAPE_UNSUPPORTED";
        }
        if (profile.hasInvalidToolCallArguments() || profile.hasMissingToolParameters()) {
            return "BEDROCK_TOOL_SCHEMA_UNSUPPORTED";
        }
        if (profile.hasNonStringOrArrayStop()) {
            return "BEDROCK_STOP_FORMAT_UNSUPPORTED";
        }
        if (profile.toolChoiceKind() != RequestProfile.ToolChoiceKind.ABSENT
                && profile.toolChoiceKind() != RequestProfile.ToolChoiceKind.AUTO) {
            return "BEDROCK_TOOL_CHOICE_UNSUPPORTED";
        }
        return null;
    }

    private static String checkOllama(RequestProfile profile) {
        if (!OLLAMA_TOP_KEYS.containsAll(profile.topLevelKeys())) {
            return "OLLAMA_UNSUPPORTED_FIELDS";
        }
        if (profile.hasMultimodalContent() || profile.toolCount() > 0 || profile.hasToolRoleHistory()) {
            return "OLLAMA_TOOLS_OR_MULTIMODAL_UNSUPPORTED";
        }
        if (!OLLAMA_MSG_KEYS.containsAll(profile.messageKeys())) {
            return "OLLAMA_MESSAGE_SHAPE_UNSUPPORTED";
        }
        return null;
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
