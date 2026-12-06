package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 只解析 userId、username、nickname，不采集联系方式等敏感字段。 */
@Component
@RequiredArgsConstructor
public class ActorSnapshotResolver {
    private final UserDirectoryPort userDirectory;

    public ActorSnapshot resolve(Long requestedUserId) {
        UserContext context = UserContextHolder.get();
        Long userId = requestedUserId != null ? requestedUserId : context == null ? null : context.getUserId();
        if (userId == null) throw new IllegalArgumentException("动态操作人不能为空");
        UserDirectoryPort.UserProfileView user = userDirectory.findUser(userId)
                .orElseThrow(() -> new IllegalArgumentException("动态操作人不存在: " + userId));
        String username = context != null && userId.equals(context.getUserId()) && context.getUsername() != null
                ? context.getUsername() : user.username();
        return new ActorSnapshot(userId, username, user.nickname());
    }
}
