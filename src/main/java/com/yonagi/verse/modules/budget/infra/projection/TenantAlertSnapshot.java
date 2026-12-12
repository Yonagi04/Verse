package com.yonagi.verse.modules.budget.infra.projection;

import lombok.Data;

/**
 * 成本告警捕获时读取的租户只读快照投影，隔离预算 Mapper 对租户实体的直接依赖。
 */
@Data
public class TenantAlertSnapshot {
    /** 租户名称。 */
    private String name;
    /** 是否开启租户动态记录（1=开启）。 */
    private Integer activityRecordingEnabled;
}
