package com.yonagi.verse.modules.tenant.web.openapi.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * OpenAPI 发送租户内公告通知请求参数。
 */
@Data
public class OpenApiTenantNotificationReqDTO {

    /** 公告严重程度：INFO / WARNING / CRITICAL。 */
    @NotBlank(message = "消息的严重程度不能为空")
    @Pattern(regexp = "^(INFO|WARNING|CRITICAL)$", message = "消息严重程度仅支持 INFO、WARNING 或 CRITICAL")
    private String severity;

    /** 公告标题（1~50 字符）。 */
    @NotBlank(message = "消息标题不能为空")
    @Size(max = 50, message = "消息标题长度不能超过50个字")
    private String title;

    /** 公告正文（1~500 字符）。 */
    @NotBlank(message = "消息内容不能为空")
    @Size(max = 500, message = "消息内容长度不能超过500个字")
    private String content;

    /** 接收者范围：1=全员，2=仅普通成员，3=仅管理员。 */
    @NotNull(message = "接收者类型不能为空")
    @Min(value = 1, message = "接收者类型仅支持 1、2 或 3")
    @Max(value = 3, message = "接收者类型仅支持 1、2 或 3")
    private Integer receiverType;
}
