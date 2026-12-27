package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 请求复杂度四档分级定义（含质量门槛、能力饱和上限与估算输出 Token 数）。
 */
public enum ComplexityTier {

    /** L1 简单任务：短问答、基础翻译、简单摘要、格式转换。 */
    L1_SIMPLE(1, 45, 70, 250, true),

    /** L2 常规任务：中等文档分析、常规写作、单文件代码、单步工具调用。 */
    L2_MODERATE(2, 65, 82, 600, true),

    /** L3 复杂任务：长上下文分析、多步工具编排、复杂代码调试与重构、严谨结构化输出。 */
    L3_COMPLEX(3, 80, 100, 1200, false),

    /** L4 深度推理：数学证明、算法推导、系统架构权衡、根因分析或显式推理请求。 */
    L4_REASONING(4, 88, 100, 2400, false);

    private final int level;
    private final int qualityThreshold;
    private final int capabilitySaturation;
    private final int estimatedOutputTokens;
    private final boolean saturateCapability;

    ComplexityTier(int level, int qualityThreshold, int capabilitySaturation,
                   int estimatedOutputTokens, boolean saturateCapability) {
        this.level = level;
        this.qualityThreshold = qualityThreshold;
        this.capabilitySaturation = capabilitySaturation;
        this.estimatedOutputTokens = estimatedOutputTokens;
        this.saturateCapability = saturateCapability;
    }

    /** 数值等级（1~4）。 */
    public int level() {
        return level;
    }

    /** 该档位要求的质量门槛分（0~100）。 */
    public int qualityThreshold() {
        return qualityThreshold;
    }

    /** 简单/常规档位的能力饱和阈值，超过后不再拉开能力分差距以把决胜权交给价格与延迟。 */
    public int capabilitySaturation() {
        return capabilitySaturation;
    }

    /** 用于估算单次调用费用的典型输出 Token 数。 */
    public int estimatedOutputTokens() {
        return estimatedOutputTokens;
    }

    /** 是否对能力分应用饱和函数。 */
    public boolean saturateCapability() {
        return saturateCapability;
    }

    /** 向上升一档（最高至 {@link #L4_REASONING}），用于低置信边界保守升级。 */
    public ComplexityTier escalateOne() {
        return switch (this) {
            case L1_SIMPLE -> L2_MODERATE;
            case L2_MODERATE -> L3_COMPLEX;
            case L3_COMPLEX, L4_REASONING -> L4_REASONING;
        };
    }

    /** 根据数值等级解析档位（越界时按上下限钳位）。 */
    public static ComplexityTier fromLevel(int level) {
        if (level <= 1) {
            return L1_SIMPLE;
        }
        if (level == 2) {
            return L2_MODERATE;
        }
        if (level == 3) {
            return L3_COMPLEX;
        }
        return L4_REASONING;
    }
}
