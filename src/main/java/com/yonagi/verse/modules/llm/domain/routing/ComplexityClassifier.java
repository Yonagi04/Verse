package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 请求复杂度分类器扩展点 SPI。
 *
 * <p>Phase 1 由 {@link HeuristicComplexityClassifier} 提供纯 Java 亚毫秒规则实现；
 * Phase 2 可无缝替换为本地 ONNX Runtime / 独立推理 Sidecar 实现而无需修改路由编排层。</p>
 */
public interface ComplexityClassifier {

    /**
     * 基于已提取的请求结构特征判定复杂度档位、任务领域与置信度（使用默认低置信升档阈值）。
     *
     * @param profile 请求特征快照
     * @return 复杂度评估结果
     */
    ComplexityAssessment classify(RequestProfile profile);

    /**
     * 基于已提取的请求结构特征与配置的低置信升档阈值判定复杂度。
     *
     * @param profile             请求特征快照
     * @param escalationThreshold 触发保守升档的置信度阈值（0.0~1.0）
     * @return 复杂度评估结果
     */
    default ComplexityAssessment classify(RequestProfile profile, double escalationThreshold) {
        return classify(profile);
    }

    /**
     * 基于调用上下文（热路径 {@code LIVE} / 只读模拟 {@code DRY_RUN} / 租户旁路 {@code TENANT_SHADOW}）执行复杂度分类。
     *
     * @param profile             请求特征快照
     * @param escalationThreshold 触发保守升档的置信度阈值（0.0~1.0）
     * @param invocationMode      调用上下文
     * @return 复杂度评估结果
     */
    default ComplexityAssessment classify(RequestProfile profile,
                                          double escalationThreshold,
                                          ClassificationInvocationMode invocationMode) {
        return classify(profile, escalationThreshold);
    }
}
