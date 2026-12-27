package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 请求任务领域分类（用于选择模型画像中的主权能力维度）。
 */
public enum TaskDomain {

    /** 通用文本理解与生成。 */
    GENERAL,

    /** 编程、调试、代码审查与重构。 */
    CODING,

    /** 数学证明、算法设计、深度逻辑推理与根因分析。 */
    REASONING
}
