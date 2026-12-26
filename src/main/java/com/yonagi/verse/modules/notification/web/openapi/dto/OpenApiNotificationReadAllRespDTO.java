package com.yonagi.verse.modules.notification.web.openapi.dto;

/**
 * OpenAPI 批量标记未读通知已读响应 DTO。
 */
public record OpenApiNotificationReadAllRespDTO(
        /** 本次实际标记为已读的通知条数。 */ int markedCount) {
}
