package com.yonagi.verse.modules.usage.api;

import java.time.LocalDateTime;

/**
 * 租户小时用量聚合重建端口，供成本补账更正后触发指定小时重算。
 */
public interface UsageProjectionPort {

    /** 按租户与小时起点重建小时聚合投影。 */
    void rebuildTenantHour(Long tenantId, LocalDateTime hour);
}
