package com.yonagi.verse.modules.notification.infra.adapter;

import com.yonagi.verse.modules.notification.api.NotificationDispatchPort;
import com.yonagi.verse.modules.notification.api.NotificationEvent;
import com.yonagi.verse.modules.notification.service.NotificationCreationService;
import com.yonagi.verse.modules.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 通知域对外派发端口实现，统一收口跨模块异步与同步站内通知写入。
 */
@Component
@RequiredArgsConstructor
public class NotificationDispatchAdapter implements NotificationDispatchPort {

    private final NotificationService notificationService;
    private final NotificationCreationService notificationCreationService;

    @Override
    public void publishNotification(Long tenantId, String type, String severity,
                                    String title, String content, Long senderId,
                                    List<Long> recipientUserIds) {
        notificationService.publishNotification(tenantId, type, severity, title, content, senderId, recipientUserIds);
    }

    @Override
    public void createAndPush(Long tenantId, String type, String severity,
                              String title, String content, Long senderId,
                              List<Long> recipientUserIds) {
        notificationService.createAndPush(tenantId, type, severity, title, content, senderId, recipientUserIds);
    }

    @Override
    public void createAndPushIfAbsent(NotificationEvent event) {
        notificationCreationService.createAndPushIfAbsent(event);
    }
}
