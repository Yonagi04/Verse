package com.yonagi.verse.modules.llm.domain.routing;

/**
 * v2 软粘性锚点不可变状态快照（对应 Redis Hash 字段 {@code sid / tier / gen / slow / updatedAt}）。
 *
 * <p>三态生命周期：</p>
 * <ul>
 *     <li>{@code EMPTY}：{@code generation == 0 && serviceId == null}（首次请求或键已过期）；</li>
 *     <li>{@code TOMBSTONE}：{@code generation > 0 && serviceId == null}（原锚点因故障失效，保留单调代际防并发复活）；</li>
 *     <li>{@code ANCHORED}：{@code generation > 0 && serviceId != null}（当前绑定活跃模型及单会话连续慢计数）。</li>
 * </ul>
 */
public record StickyAnchorState(
        /** 绑定的 LLM 服务业务 ID（空态或墓碑态时为 {@code null}）。 */
        Long serviceId,
        /** 最近成功路由的复杂度等级（1~4，无活跃锚点时为 0）。 */
        int tierLevel,
        /** 单调递增代际版本号（用于 Redis Lua CAS 防止并行晚返回覆写旧模型）。 */
        long generation,
        /** 当前锚定模型在单会话内的连续慢响应计数。 */
        int consecutiveSlowCount,
        /** 最近写入时间戳（毫秒）。 */
        long updatedAtMs
) {

    /** 空锚点常量（首次请求或键已自然过期）。 */
    public static final StickyAnchorState EMPTY = new StickyAnchorState(null, 0, 0L, 0, 0L);

    public StickyAnchorState {
        if (serviceId != null && serviceId <= 0L) {
            serviceId = null;
        }
        if (tierLevel < 0) {
            tierLevel = 0;
        }
        if (generation < 0L) {
            generation = 0L;
        }
        if (consecutiveSlowCount < 0) {
            consecutiveSlowCount = 0;
        }
        if (updatedAtMs < 0L) {
            updatedAtMs = 0L;
        }
    }

    /** 是否存在有效的活跃模型锚点。 */
    public boolean hasActiveAnchor() {
        return serviceId != null && serviceId > 0L && generation > 0L;
    }

    /** 是否处于故障墓碑态（无活跃模型但持有单调代际）。 */
    public boolean isTombstone() {
        return serviceId == null && generation > 0L;
    }

    /** 是否完全为空（无锚点且无历史代际）。 */
    public boolean isEmpty() {
        return serviceId == null && generation == 0L;
    }

    /** 返回供 Lua CAS 脚本使用的预期服务 ID（空态或墓碑态为 {@code 0L}）。 */
    public long expectedServiceIdOrZero() {
        return serviceId == null ? 0L : serviceId;
    }
}
