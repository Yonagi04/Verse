package com.yonagi.verse.modules.tenant.api;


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
}
