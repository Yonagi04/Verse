package com.yonagi.verse.modules.notification.web.openapi.dto;

/**
 * OpenAPI 未读通知计数响应 DTO。
 */
public record OpenApiNotificationUnreadCountRespDTO(
        /** 近 90 天本人未读通知数量。 */ long unreadCount) {
}
