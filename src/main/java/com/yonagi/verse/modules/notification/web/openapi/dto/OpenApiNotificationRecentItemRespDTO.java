package com.yonagi.verse.modules.notification.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OpenAPI 租户近期公告单条响应 DTO（仅包含 {@code ANNOUNCEMENT} 公告类型）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiNotificationRecentItemRespDTO {

    /** 通知业务唯一标识（字符串）。 */
    private String notificationId;

    /** 公告标题。 */
    private String title;

    /** 公告正文。 */
    private String content;

    /** 公告严重级别：INFO / WARNING / CRITICAL。 */
    private String severity;

    /** 公告创建时间（上海时区秒级 ISO-8601）。 */
    private String createdAt;
}
