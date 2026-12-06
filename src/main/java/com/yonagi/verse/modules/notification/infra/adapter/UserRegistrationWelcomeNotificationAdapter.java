package com.yonagi.verse.modules.notification.infra.adapter;

import com.yonagi.verse.common.async.api.ReliableDomainEventPublisher;
import com.yonagi.verse.modules.notification.api.NotificationEvent;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.identity.api.UserRegistrationWelcomeNotifier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 通知域对新用户注册欢迎消息扩展点的实现（通过 Outbox 与注册事务原子提交）。
 */
@Component
@RequiredArgsConstructor
public class UserRegistrationWelcomeNotificationAdapter implements UserRegistrationWelcomeNotifier {

    private static final String WELCOME_MESSAGE_TITLE = "欢迎使用 Verse！";
    private static final String WELCOME_MESSAGE_CONTENT = "你好, %s！欢迎使用 Verse！";

    private final ReliableDomainEventPublisher reliableEvents;

    @Override
    public void notifyUserRegistered(Long userId, String nickname, Long personalTenantId) {
        NotificationEvent welcome = new NotificationEvent();
        welcome.setNotificationId(SnowflakeIdUtil.nextId());
        welcome.setTenantId(personalTenantId);
        welcome.setType("SYSTEM");
        welcome.setSeverity("INFO");
        welcome.setTitle(WELCOME_MESSAGE_TITLE);
        welcome.setContent(String.format(WELCOME_MESSAGE_CONTENT, nickname));
        welcome.setRecipientUserIds(List.of(userId));
        welcome.setKey(userId.toString());
        reliableEvents.publish(welcome, personalTenantId);
    }
}
