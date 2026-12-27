package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 请求复杂度分类器扩展点 SPI。
 *
 * <p>Phase 1 由 {@link HeuristicComplexityClassifier} 提供纯 Java 亚毫秒规则实现；
 * Phase 2 可无缝替换为本地 ONNX Runtime / 独立推理 Sidecar 实现而无需修改路由编排层。</p>
 */
public interface ComplexityClassifier {

    /**
     * 基于已提取的请求结构特征判定复杂度档位、任务领域与置信度。
     *
     * @param profile 请求特征快照
     * @return 复杂度评估结果
     */
    ComplexityAssessment classify(RequestProfile profile);
}
