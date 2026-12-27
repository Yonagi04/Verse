package com.yonagi.verse.modules.llm.domain.routing;

import java.util.Locale;

/**
 * 未配置定价（UNPRICED）模型在成本维度评分中的处理策略（永不排除未定价模型）。
 */
public enum UnpricedModelPolicy {

    /** 中位价兜底：按候选池中已定价模型的中位估算费用参与评分。 */
    MEDIAN_FALLBACK,

    /** 轻微惩罚：按候选池中已定价模型的 75 分位估算费用参与评分。 */
    PENALIZE;

    /** 解析枚举，不合法返回 {@code null}。 */
    public static UnpricedModelPolicy parseOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (UnpricedModelPolicy value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}
