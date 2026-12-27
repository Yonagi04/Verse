package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 融合后的模型能力画像（由三层合并得出：租户显式覆写 &gt; 平台先验目录 &gt; 自动启发式推断）。
 *
 * @param capabilityTier 能力档位（1=经济轻量, 2=均衡主力, 3=旗舰高能, 4=顶级推理）
 * @param generalScore   通用理解与生成能力分（0~100）
 * @param reasoningScore 深度推理与数学能力分（0~100）
 * @param codingScore    编程与调试能力分（0~100）
 * @param speedScore     冷启动先验速度参考分（0~100）
 * @param priorityBoost  租户人工优先级偏置（-20~+20）
 * @param profileSource  画像来源标记（TENANT_OVERRIDE / CATALOG / HEURISTIC）
 */
public record ModelCapabilityProfile(
        /** 能力档位（1~4）。 */
        int capabilityTier,
        /** 通用能力分（0~100）。 */
        int generalScore,
        /** 推理能力分（0~100）。 */
        int reasoningScore,
        /** 代码能力分（0~100）。 */
        int codingScore,
        /** 先验速度参考分（0~100）。 */
        int speedScore,
        /** 租户人工优先级偏置（-20~+20）。 */
        int priorityBoost,
        /** 画像主来源（TENANT_OVERRIDE / CATALOG / HEURISTIC）。 */
        String profileSource
) {

    /** 租户显式覆写来源标识。 */
    public static final String SOURCE_TENANT_OVERRIDE = "TENANT_OVERRIDE";
    /** 平台先验目录匹配来源标识。 */
    public static final String SOURCE_CATALOG = "CATALOG";
    /** 元数据自动启发式推断来源标识。 */
    public static final String SOURCE_HEURISTIC = "HEURISTIC";

    /** 计算该模型在指定任务领域下的有效能力分（0~100）。 */
    public double effectiveCapabilityScore(TaskDomain domain, boolean hasReasoningTag) {
        double raw = switch (domain) {
            case CODING -> 0.70D * codingScore + 0.30D * generalScore;
            case REASONING -> 0.70D * reasoningScore + 0.30D * generalScore + (hasReasoningTag ? 5.0D : 0.0D);
            case GENERAL -> generalScore;
        };
        return Math.min(100.0D, Math.max(0.0D, raw));
    }
}
