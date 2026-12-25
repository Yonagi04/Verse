package com.yonagi.verse.modules.tenant.web.openapi.dto;

import com.yonagi.verse.modules.tenant.web.dto.TenantOverviewRespDTO;
import lombok.Data;

import java.util.List;

/**
 * OpenAPI 单租户聚合概览响应（统一 String ID 与上海时区 ISO-8601 时间戳）。
 */
@Data
public class OpenApiTenantOverviewRespDTO {

    /** 租户业务 ID（字符串）。 */
    private String tenantId;

    /** 当前有效成员总数（聚合降级时可为空）。 */
    private Long memberCount;

    /** 已启用 LLM 模型服务总数（聚合降级时可为空）。 */
    private Long availableServiceCount;

    /** 管理员待审批加入申请数（普通成员或个人租户为空）。 */
    private Long pendingJoinRequestCount;

    /** 按目标租户角色裁剪的近 30 天用量摘要。 */
    private TenantOverviewRespDTO.Usage usage;

    /** 近 30 天统计窗口起点（上海时区 ISO-8601）。 */
    private String from;

    /** 近 30 天统计窗口终点（不含，上海时区 ISO-8601）。 */
    private String to;

    /** 用量投影最近更新时间（上海时区 ISO-8601，无记录时为空）。 */
    private String updatedAt;

    /** 用量投影配置延迟分钟数。 */
    private Integer dataDelayMinutes;

    /** 最多三条脱敏动态摘要（关闭记录或降级时为空）。 */
    private List<TenantOverviewRespDTO.Activity> recentActivities;
}
