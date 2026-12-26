package com.yonagi.verse.modules.notification.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OpenAPI 站内通知纯只读详情响应 DTO。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiNotificationDetailRespDTO {

    /** 通知业务唯一标识（字符串）。 */
    private String notificationId;

    /** 通知类型：SYSTEM / ANNOUNCEMENT。 */
    private String type;

    /** 通知严重级别：INFO / WARNING / CRITICAL。 */
    private String severity;

    /** 通知标题。 */
    private String title;

    /** 通知正文。 */
    private String content;

    /** 发送者用户 ID（字符串，系统通知为空）。 */
    private String senderId;

    /** 当前是否已读。 */
    private Boolean read;

    /** 已读时间（上海时区秒级 ISO-8601，未读为空）。 */
    private String readAt;

    /** 通知创建时间（上海时区秒级 ISO-8601）。 */
    private String createdAt;
}
