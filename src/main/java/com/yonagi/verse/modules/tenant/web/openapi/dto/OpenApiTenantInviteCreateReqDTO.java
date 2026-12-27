package com.yonagi.verse.modules.tenant.web.openapi.dto;

import jakarta.validation.constraints.Future;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * OpenAPI 创建租户邀请码请求参数（请求体可整体省略，省略 expiresAt 表示永久有效）。
 */
@Data
public class OpenApiTenantInviteCreateReqDTO {

    /** 邀请码过期时间（带时区 ISO-8601，非空时必须晚于当前时间）。 */
    @Future(message = "邀请码过期时间必须晚于当前时间")
    private OffsetDateTime expiresAt;
}
