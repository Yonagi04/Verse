package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 请求复杂度分类结果的实际生效来源与降级标识。
 */
public enum ClassificationSource {
    /** 纯启发式规则分类生效（mode=HEURISTIC、SHADOW_COMPARE 主结论、确定性短路或 TENANT_SHADOW）。 */
    HEURISTIC,
    /** 结构硬地板 + 本地 ONNX 语义原型混合融合生效。 */
    SEMANTIC_HYBRID,
    /** 语义相似度低于最低门槛弃权，沿用启发式规则结论。 */
    HEURISTIC_SEMANTIC_ABSTAIN,
    /** 本地 ONNX 引擎未就绪或模型缺失，静默降级回启发式规则。 */
    HEURISTIC_FALLBACK_UNAVAILABLE,
    /** 本地 ONNX 单次推理超时，静默降级回启发式规则。 */
    HEURISTIC_FALLBACK_TIMEOUT,
    /** 本地 ONNX 并发槽位或 Dry-Run 信号量满载，静默降级回启发式规则。 */
    HEURISTIC_FALLBACK_OVERLOAD,
    /** 本地 ONNX 推理运行时异常，静默降级回启发式规则。 */
    HEURISTIC_FALLBACK_ERROR
}
