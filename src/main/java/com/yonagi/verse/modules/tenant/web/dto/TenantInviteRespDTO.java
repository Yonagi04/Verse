package com.yonagi.verse.modules.tenant.web.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

import java.util.Date;

/**
 * 租户邀请码创建响应 DTO。
 */
@Data
public class TenantInviteRespDTO {

    /** 邀请码记录 ID（字符串防前端精度丢失）。 */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long inviteId;

    /** 邀请码字符串。 */
    private String inviteCode;

    /** 完整邀请加入链接。 */
    private String inviteUrl;

    /** 邀请码过期时间（null 表示永久有效）。 */
    private Date expiresAt;
}
