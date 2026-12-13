package com.yonagi.verse.modules.llm.domain;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;

/**
 * LLM 模型操作与上游协议的租户方案校验规则。
 */
public final class LlmPlanPolicy {

    private LlmPlanPolicy() {
    }

    /** 判断指定客户端操作是否在当前方案允许范围内。 */
    public static boolean isOperationAllowed(TenantPlanEntitlement entitlement, ModelOperation operation) {
        if (operation == null) {
            return true;
        }
        return switch (operation) {
            case CHAT_COMPLETIONS, RESPONSES, EMBEDDINGS -> true;
            case IMAGE_GENERATION, TRANSCRIPTION, SPEECH, RERANK -> entitlement.multimodalEnabled();
        };
    }

    /** 判断指定上游协议是否在当前方案允许范围内。 */
    public static boolean isProtocolAllowed(TenantPlanEntitlement entitlement, UpstreamProtocol protocol) {
        if (protocol == null) {
            return true;
        }
        return switch (protocol) {
            case OPENAI_COMPAT, ANTHROPIC_MESSAGES, GEMINI_GENERATE_CONTENT, OLLAMA_NATIVE -> true;
            case OPENROUTER_RERANK -> entitlement.openRouterRerankEnabled();
            case AZURE_OPENAI_V1, AZURE_OPENAI_DEPLOYMENT, BEDROCK_CONVERSE ->
                    entitlement.enterpriseCloudProtocolEnabled();
        };
    }

    /** 校验指定操作与协议均受当前租户方案支持，不满足时抛 {@link TenantPlanErrorCodeEnum#PLAN_FEATURE_NOT_AVAILABLE}。 */
    public static void requireAllowed(TenantPlanEntitlement entitlement,
                                      ModelOperation operation,
                                      UpstreamProtocol protocol) {
        if (!isOperationAllowed(entitlement, operation)) {
            throw new ClientException("当前方案不支持多模态及重排能力（" + operation.name() + "），请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        if (!isProtocolAllowed(entitlement, protocol)) {
            String required = protocol == UpstreamProtocol.OPENROUTER_RERANK ? "标准版或尊享版" : "尊享版";
            throw new ClientException("当前方案不支持上游协议（" + protocol.name() + "），请升级至" + required,
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
    }
}
