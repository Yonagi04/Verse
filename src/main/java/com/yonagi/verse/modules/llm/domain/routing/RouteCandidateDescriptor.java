package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;

import java.util.Map;
import java.util.Set;

/**
 * 租户候选模型静态视图（用于领域层硬过滤、画像计算与多目标打分，不携带上游密钥密文）。
 *
 * @param serviceId             LLM 服务业务 ID
 * @param name                  租户内服务别名
 * @param provider              供应商标识
 * @param modelName             上游模型名
 * @param providerSettings      校验后的供应商设置 JSON（可空）
 * @param contextWindow         上下文长度上限（可空）
 * @param maxOutputTokens       API 转发输出 Token 上限（可空）
 * @param rateLimitRpm          模型级 RPM 上限（可空）
 * @param rateLimitTpm          模型级 TPM 上限（可空）
 * @param operationProtocols    该服务已启用且经 {@code AdapterRegistry} 校验的操作到协议映射
 * @param tags                  该服务绑定的能力标签编码集合
 * @param participateInAuto     是否参与智能路由候选池
 * @param overrideTier          租户覆写能力档位（1~4，可空）
 * @param overrideGeneralScore  租户覆写通用能力分（0~100，可空）
 * @param overrideReasoningScore 租户覆写推理能力分（0~100，可空）
 * @param overrideCodingScore   租户覆写代码能力分（0~100，可空）
 * @param priorityBoost         租户人工优先级偏置（-20~+20）
 */
public record RouteCandidateDescriptor(
        /** LLM 服务业务 ID。 */
        Long serviceId,
        /** 服务别名。 */
        String name,
        /** 供应商标识。 */
        String provider,
        /** 上游真实模型名。 */
        String modelName,
        /** 供应商协议设置 JSON。 */
        String providerSettings,
        /** 上下文长度上限。 */
        Long contextWindow,
        /** API 转发输出 Token 上限。 */
        Long maxOutputTokens,
        /** 模型级 RPM 上限。 */
        Integer rateLimitRpm,
        /** 模型级 TPM 上限。 */
        Integer rateLimitTpm,
        /** 已启用操作到上游协议的映射。 */
        Map<ModelOperation, UpstreamProtocol> operationProtocols,
        /** 模型能力标签集合。 */
        Set<String> tags,
        /** 是否参与智能路由候选池。 */
        boolean participateInAuto,
        /** 能力档位覆写（可空）。 */
        Integer overrideTier,
        /** 通用能力分覆写（可空）。 */
        Integer overrideGeneralScore,
        /** 推理能力分覆写（可空）。 */
        Integer overrideReasoningScore,
        /** 代码能力分覆写（可空）。 */
        Integer overrideCodingScore,
        /** 租户优先级偏置（-20~+20）。 */
        int priorityBoost
) {

    /** 返回该模型针对指定操作绑定的上游协议（不支持返回 {@code null}）。 */
    public UpstreamProtocol protocolFor(ModelOperation operation) {
        return operationProtocols == null ? null : operationProtocols.get(operation);
    }

    /** 判断是否包含指定能力标签。 */
    public boolean hasTag(String tagCode) {
        return tags != null && tags.contains(tagCode);
    }
}
