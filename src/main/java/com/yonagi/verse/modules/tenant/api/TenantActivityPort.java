package com.yonagi.verse.modules.tenant.api;

import java.util.Map;

/**
 * 租户动态记录公开端口，供业务域在事务内可靠暂存成员操作或系统事实动态。
 */
public interface TenantActivityPort {

    /** 仅在当前事务观察到租户动态开关开启时记录普通动态。 */
    boolean record(Long tenantId, TenantActivityDraft draft);

    /** 记录开关变更首/末事件（绕过更新后的开关过滤）。 */
    void recordToggle(Long tenantId, TenantActivityDraft draft);

    /** 按触发时刻已固化的开关快照写入系统事实动态。 */
    void recordSystemSnapshot(SystemActivitySnapshot snapshot);

    /**
     * 以系统身份（{@code actorType = SYSTEM}）可靠记录套餐到期降级或自动续费订阅关键生命周期事件，
     * 不依赖操作人 {@code UserContext}，用于定时任务与 Webhook 线程。
     *
     * @param tenantId   团队租户业务 ID
     * @param eventId    幂等事件唯一标识（可选，空则由发布层生成）
     * @param type       系统允许的套餐/订阅事件类型
     * @param tenantName 租户名称快照
     * @param details    符合事件详情白名单的键值对
     */
    default void recordSystemPlanActivity(Long tenantId,
                                          String eventId,
                                          TenantActivityType type,
                                          String tenantName,
                                          Map<String, Object> details) {
    }
}
