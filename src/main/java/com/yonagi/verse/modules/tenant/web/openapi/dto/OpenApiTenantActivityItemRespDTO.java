package com.yonagi.verse.modules.tenant.web.openapi.dto;

import com.yonagi.verse.modules.tenant.web.dto.TenantActivityDetailRespDTO;
import lombok.Data;

/**
 * OpenAPI 租户操作动态单条记录响应（统一 String ID 与上海时区 ISO-8601 时间戳）。
 */
@Data
public class OpenApiTenantActivityItemRespDTO {

    /** 幂等事件 ID。 */
    private String eventId;

    /** 动态分类。 */
    private String category;

    /** 动态类型编码。 */
    private String activityType;

    /** 操作人类型（USER / SYSTEM）。 */
    private String actorType;

    /** 操作人用户业务 ID（字符串，系统操作为 null）。 */
    private String actorUserId;

    /** 操作人用户名快照。 */
    private String actorUsername;

    /** 操作人昵称展示值。 */
    private String actorNickname;

    /** 目标资源类型。 */
    private String targetType;

    /** 目标资源业务 ID（字符串）。 */
    private String targetId;

    /** 目标资源名称快照。 */
    private String targetName;

    /** 经过白名单过滤的结构化动态详情。 */
    private TenantActivityDetailRespDTO details;

    /** 业务发生时间（上海时区 ISO-8601 字符串）。 */
    private String occurredAt;
}
