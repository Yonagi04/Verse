package com.yonagi.verse.modules.usage.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.usage.api.PersonalUsageAccessPort;
import com.yonagi.verse.modules.usage.api.UsageOutboxProperties;
import com.yonagi.verse.modules.usage.infra.config.UserModelUsageProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 本人能力不查询租户成员关系；写入与注销共用资源行锁。 */
@Service @RequiredArgsConstructor
public class UserModelUsageAccessPolicy implements PersonalUsageAccessPort {
    private final UserDirectoryPort users;
    private final UserModelUsageProperties properties;
    private final UsageOutboxProperties outbox;

    @Override
    public boolean collecting() { return properties.isProjectionEnabled() && outbox.isEnabled(); }

    @Override
    public UserDirectoryPort.UserContactView read(Long userId) {
        if (userId == null) throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        return valid(users.findUserContact(userId).orElse(null));
    }

    @Override
    public UserDirectoryPort.UserContactView lock(Long userId) {
        if (userId == null) throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        return valid(users.lockActiveUserForUpdate(userId).orElse(null));
    }

    private UserDirectoryPort.UserContactView valid(UserDirectoryPort.UserContactView user) {
        if (user == null || !Integer.valueOf(1).equals(user.status()) || !Integer.valueOf(0).equals(user.delFlag()))
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        return user;
    }
}
