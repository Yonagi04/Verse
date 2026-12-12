package com.yonagi.verse.modules.tenant.infra.projection;

import lombok.Data;
import lombok.experimental.Accessors;

import java.util.Date;

/**
 * 租户加入申请分页列表行投影。
 */
@Data
@Accessors(chain = true)
public class TenantJoinRequestListProjection {

    /** 加入申请业务 ID。 */
    private Long requestId;

    /** 申请人用户 ID。 */
    private Long userId;

    /** 申请人用户名。 */
    private String username;

    /** 使用的邀请码。 */
    private String inviteCode;

    /** 申请状态。 */
    private String status;

    /** 审核人用户名。 */
    private String reviewedBy;

    /** 审核意见。 */
    private String reviewComment;

    /** 申请时间。 */
    private Date requestedAt;

    /** 审核时间。 */
    private Date reviewedAt;
}
