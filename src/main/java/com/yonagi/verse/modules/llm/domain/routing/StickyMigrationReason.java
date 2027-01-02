package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 软粘性触发主动迁出或破粘的原因枚举（严格限定低基数监控指标标签取值）。
 */
public enum StickyMigrationReason {

    /** 未发生故障/高延迟/不可用迁移。 */
    NONE("none", null),

    /** 原粘性模型处于被动冷却期。 */
    COOLDOWN("cooldown", "migrated_cooldown"),

    /** 原粘性模型触发全局相对高延迟退避（Layer 1）。 */
    LATENCY_GLOBAL("latency_global", "migrated_latency"),

    /** 原粘性模型触发单会话连续慢响应退避（Layer 2）。 */
    LATENCY_SESSION("latency_session", "migrated_latency"),

    /** 原粘性模型停用、移出组、熔断、限流饱和、预算耗尽、能力不兼容或未过质量门槛。 */
    UNAVAILABLE("unavailable", "broken_unavailable");

    private final String metricTag;
    private final String stickinessResultTag;

    StickyMigrationReason(String metricTag, String stickinessResultTag) {
        this.metricTag = metricTag;
        this.stickinessResultTag = stickinessResultTag;
    }

    /** 对应 {@code verse.llm.routing.stickiness.migration} 的 {@code reason} 标签值。 */
    public String metricTag() {
        return metricTag;
    }

    /** 对应 {@code verse.llm.routing.stickiness} 的 {@code result} 标签值（NONE 时为 {@code null}）。 */
    public String stickinessResultTag() {
        return stickinessResultTag;
    }

    /** 是否属于双层高延迟退避破粘。 */
    public boolean isLatencyBackoff() {
        return this == LATENCY_GLOBAL || this == LATENCY_SESSION;
    }
}
