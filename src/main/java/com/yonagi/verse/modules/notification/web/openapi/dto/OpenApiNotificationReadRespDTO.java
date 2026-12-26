package com.yonagi.verse.modules.notification.web.openapi.dto;

/**
 * OpenAPI 单条通知标已读响应 DTO。
 */
public record OpenApiNotificationReadRespDTO(
        /** 已标记已读的通知业务标识。 */ String notificationId,
        /** 标记后的已读状态（恒为 true）。 */ Boolean read) {
}
