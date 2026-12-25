package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.Data;

/**
 * OpenAPI 租户加入申请单条响应。
 */
@Data
public class OpenApiTenantJoinRequestRespDTO {

    /** 申请单业务 ID（字符串）。 */
    private String requestId;

    /** 申请人用户 ID（字符串）。 */
    private String userId;

    /** 申请人用户名。 */
    private String username;

    /** 使用的邀请码。 */
    private String inviteCode;

    /** 申请状态：PENDING / APPROVED / REJECTED。 */
    private String status;

    /** 审批人标识（待审批时为 null）。 */
    private String reviewedBy;

    /** 审批意见（可为 null）。 */
    private String reviewComment;

    /** 申请提交时间（上海时区 ISO-8601 字符串）。 */
    private String requestedAt;

    /** 审批处理时间（上海时区 ISO-8601 字符串，待审批时为 null）。 */
    private String reviewedAt;
}
