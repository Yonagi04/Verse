package com.yonagi.verse.modules.identity.service;

import com.yonagi.verse.common.async.EventTag;
import com.yonagi.verse.common.async.api.DomainEventHandler;
import com.yonagi.verse.modules.identity.api.UserClosedEvent;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.api.UserClosedAsyncCleaner;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;

/** 各领域清理独立提交且幂等，失败由 MQ 重试；不依赖注销请求的认证上下文。 */
@Component
@RequiredArgsConstructor
public class UserClosedEventHandler implements DomainEventHandler<UserClosedEvent> {

    private final UserMapper users;
    private final List<UserClosedAsyncCleaner> cleaners;
    private final UserAccountCleanupService cleanup;

    @Override
    public String eventType() {
        return EventTag.USER_CLOSED;
    }

    @Override
    public Class<UserClosedEvent> eventClass() {
        return UserClosedEvent.class;
    }

    @Override
    public void onEvent(UserClosedEvent event) {
        if (event == null || event.getUserId() == null || event.getUserId() <= 0
                || event.getEventId() == null || event.getEventId().isBlank()) {
            throw new IllegalArgumentException("注销清理事件缺少用户或事件标识");
        }
        UserDO user = users.selectCleanupState(event.getUserId());
        if (!UserAccountCleanupService.isClosed(user)) {
            throw new IllegalStateException("只能清理已注销账号的资源");
        }
        if (user.getResourceCleanupAt() == null && cleaners != null) {
            cleaners.stream()
                    .sorted(Comparator.comparingInt(UserClosedAsyncCleaner::order))
                    .forEach(cleaner -> cleaner.cleanClosedUser(event.getUserId()));
        }
        cleanup.cleanUsageBatch(event);
    }
}
