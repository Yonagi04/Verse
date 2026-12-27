package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.Data;

/**
 * OpenAPI 创建租户邀请码成功响应（含 inviteId 便于串联启停操作）。
 */
@Data
public class OpenApiTenantInviteCreatedRespDTO {

    /** 邀请码记录 ID（字符串）。 */
    private String inviteId;

    /** 邀请码字符串。 */
    private String inviteCode;

    /** 完整邀请链接。 */
    private String inviteUrl;

    /** 过期时间（上海时区 ISO-8601 字符串，永久有效为 null）。 */
    private String expiresAt;
}
