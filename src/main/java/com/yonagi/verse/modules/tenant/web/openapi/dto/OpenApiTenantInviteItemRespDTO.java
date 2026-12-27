package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.Data;

/**
 * OpenAPI 租户邀请码列表单条响应。
 */
@Data
public class OpenApiTenantInviteItemRespDTO {

    /** 邀请码记录 ID（字符串）。 */
    private String inviteId;

    /** 邀请码字符串。 */
    private String code;

    /** 完整邀请链接。 */
    private String inviteUrl;

    /** 创建人用户 ID（字符串）。 */
    private String createdBy;

    /** 创建人用户名。 */
    private String createdByUsername;

    /** 累计使用次数。 */
    private Integer usageCount;

    /** 当前是否处于启用状态。 */
    private Boolean active;

    /** 过期时间（上海时区 ISO-8601 字符串，永久有效为 null）。 */
    private String expiresAt;

    /** 创建时间（上海时区 ISO-8601 字符串）。 */
    private String createdAt;
}
