package com.yonagi.verse.modules.llm.domain.routing;

import java.util.Locale;

/**
 * 模型被动冷却触发原因（用于区分可退避重试的 429 限流冷却与不可恢复的认证/连续 5xx 冷却）。
 */
public enum CooldownReason {

    /** 未处于冷却或原因未知。 */
    NONE(0),

    /** 上游 429 限流触发的短暂冷却（Responses 强绑定场景快速返回 HTTP 429 与动态 Retry-After）。 */
    RATE_LIMIT(1),

    /** 上游连续 5xx 健康失败触发的短暂冷却。 */
    SERVER_ERROR(2),

    /** 上游 401/403 凭证认证失败触发的冷却（平手时最高严重度优先）。 */
    AUTH_FAILURE(3);

    private final int priority;

    CooldownReason(int priority) {
        this.priority = priority;
    }

    /** 冷却截止时间相同时的合并优先级（数值越大越优先）。 */
    public int priority() {
        return priority;
    }

    /** 安全解析枚举名称，非法或空字符串回退为 {@link #NONE}。 */
    public static CooldownReason parseOrNone(String raw) {
        if (raw == null || raw.isBlank()) {
            return NONE;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (CooldownReason reason : values()) {
            if (reason.name().equals(normalized)) {
                return reason;
            }
        }
        return NONE;
    }

    /**
     * 合并两个候选冷却状态：已过期一律归 {@link #NONE}；更大截止时间胜出；截止时间相同时按
     * {@code AUTH_FAILURE > SERVER_ERROR > RATE_LIMIT > NONE} 优先级胜出。
     */
    public static CooldownReason merge(long untilA, CooldownReason reasonA,
                                       long untilB, CooldownReason reasonB,
                                       long nowMs) {
        long effectiveUntil = Math.max(untilA, untilB);
        if (effectiveUntil <= nowMs) {
            return NONE;
        }
        CooldownReason safeA = reasonA == null ? NONE : reasonA;
        CooldownReason safeB = reasonB == null ? NONE : reasonB;
        if (untilA > untilB) {
            return safeA;
        }
        if (untilB > untilA) {
            return safeB;
        }
        return safeA.priority >= safeB.priority ? safeA : safeB;
    }
}
