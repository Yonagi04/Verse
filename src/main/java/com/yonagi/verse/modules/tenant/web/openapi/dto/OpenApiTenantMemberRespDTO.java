package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.Data;

/**
 * OpenAPI 租户成员单条信息响应。
 */
@Data
public class OpenApiTenantMemberRespDTO {

    /** 成员用户业务 ID（字符串）。 */
    private String userId;

    /** 用户名。 */
    private String username;

    /** 昵称。 */
    private String nickname;

    /** 成员在租户中的角色：SUPER_ADMIN / ADMIN / MEMBER。 */
    private String role;

    /** 加入租户时间（上海时区 ISO-8601 字符串）。 */
    private String joinedAt;
}
