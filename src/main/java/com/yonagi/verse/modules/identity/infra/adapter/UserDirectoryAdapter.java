package com.yonagi.verse.modules.identity.infra.adapter;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.identity.api.CurrentTenantState;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 账号域目录与行锁适配器，封装对 {@code UserMapper} 的跨模块访问。
 */
@Component
@RequiredArgsConstructor
public class UserDirectoryAdapter implements UserDirectoryPort {

    private final UserMapper userMapper;

    @Override
    public Optional<UserProfileView> findUser(Long userId) {
        if (userId == null) {
            return Optional.empty();
        }
        UserDO user = userMapper.selectOne(Wrappers.lambdaQuery(UserDO.class)
                .select(UserDO::getUserId, UserDO::getUsername, UserDO::getNickname,
                        UserDO::getAvatar, UserDO::getStatus, UserDO::getDelFlag, UserDO::getLastActiveTenantId)
                .eq(UserDO::getUserId, userId));
        return Optional.ofNullable(user).map(UserDirectoryAdapter::toProfile);
    }

    @Override
    public Optional<UserProfileView> findActiveUser(Long userId) {
        if (userId == null) {
            return Optional.empty();
        }
        UserDO user = userMapper.selectOne(Wrappers.lambdaQuery(UserDO.class)
                .select(UserDO::getUserId, UserDO::getUsername, UserDO::getNickname,
                        UserDO::getAvatar, UserDO::getStatus, UserDO::getDelFlag, UserDO::getLastActiveTenantId)
                .eq(UserDO::getUserId, userId)
                .eq(UserDO::getStatus, 1)
                .eq(UserDO::getDelFlag, 0));
        return Optional.ofNullable(user).map(UserDirectoryAdapter::toProfile);
    }

    @Override
    public Optional<UserProfileView> findNotDeletedUser(Long userId) {
        if (userId == null) {
            return Optional.empty();
        }
        UserDO user = userMapper.selectOne(Wrappers.lambdaQuery(UserDO.class)
                .select(UserDO::getUserId, UserDO::getUsername, UserDO::getNickname,
                        UserDO::getAvatar, UserDO::getStatus, UserDO::getDelFlag, UserDO::getLastActiveTenantId)
                .eq(UserDO::getUserId, userId)
                .eq(UserDO::getDelFlag, 0));
        return Optional.ofNullable(user).map(UserDirectoryAdapter::toProfile);
    }

    @Override
    public Map<Long, UserProfileView> findUsersByIds(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        return userMapper.selectList(Wrappers.lambdaQuery(UserDO.class)
                        .select(UserDO::getUserId, UserDO::getUsername, UserDO::getNickname,
                                UserDO::getAvatar, UserDO::getStatus, UserDO::getDelFlag, UserDO::getLastActiveTenantId)
                        .in(UserDO::getUserId, userIds))
                .stream()
                .collect(Collectors.toMap(UserDO::getUserId, UserDirectoryAdapter::toProfile, (a, b) -> a));
    }

    @Override
    public Optional<UserContactView> findActiveUserContact(Long userId) {
        if (userId == null) {
            return Optional.empty();
        }
        UserDO user = userMapper.selectOne(Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getUserId, userId)
                .eq(UserDO::getStatus, 1)
                .eq(UserDO::getDelFlag, 0));
        return Optional.ofNullable(user).map(UserDirectoryAdapter::toContact);
    }

    @Override
    public Optional<UserContactView> findUserContact(Long userId) {
        if (userId == null) {
            return Optional.empty();
        }
        UserDO user = userMapper.selectOne(Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getUserId, userId));
        return Optional.ofNullable(user).map(UserDirectoryAdapter::toContact);
    }

    @Override
    public Optional<UserProfileView> lockActiveUserForShare(Long userId) {
        return Optional.ofNullable(userMapper.selectActiveUserForShare(userId))
                .map(UserDirectoryAdapter::toProfile);
    }

    @Override
    public Optional<UserContactView> lockActiveUserContactForShare(Long userId) {
        return Optional.ofNullable(userMapper.selectActiveUserForShare(userId))
                .map(UserDirectoryAdapter::toContact);
    }

    @Override
    public Optional<UserContactView> lockActiveUserForUpdate(Long userId) {
        return Optional.ofNullable(userMapper.selectActiveUserForUpdate(userId))
                .map(UserDirectoryAdapter::toContact);
    }

    @Override
    public Optional<UserProfileView> lockResourceOwner(Long userId) {
        return Optional.ofNullable(userMapper.lockResourceOwner(userId))
                .map(UserDirectoryAdapter::toProfile);
    }

    @Override
    public CurrentTenantState selectCurrentTenantState(Long userId) {
        return userMapper.selectCurrentTenantState(userId);
    }

    @Override
    public int compareAndSetCurrentTenant(Long userId, Long expectedTenantId, Long newTenantId) {
        return userMapper.compareAndSetCurrentTenant(userId, expectedTenantId, newTenantId);
    }

    @Override
    public int updateCurrentTenant(Long userId, Long tenantId) {
        return userMapper.updateCurrentTenant(userId, tenantId);
    }

    @Override
    public void updateLastActiveTenantId(Long userId, Long tenantId) {
        userMapper.update(Wrappers.lambdaUpdate(UserDO.class)
                .eq(UserDO::getUserId, userId)
                .set(UserDO::getLastActiveTenantId, tenantId));
    }

    @Override
    public int fallbackCurrentTenant(Long userId, Long closedTenantId) {
        return userMapper.fallbackCurrentTenant(userId, closedTenantId);
    }

    @Override
    public int fallbackUsersFromClosedTenant(Long closedTenantId) {
        return userMapper.fallbackUsersFromClosedTenant(closedTenantId);
    }

    public static UserProfileView toProfile(UserDO user) {
        return new UserProfileView(
                user.getUserId(),
                user.getUsername(),
                user.getNickname(),
                user.getAvatar(),
                user.getStatus(),
                user.getDelFlag(),
                user.getLastActiveTenantId());
    }

    public static UserContactView toContact(UserDO user) {
        return new UserContactView(
                user.getUserId(),
                user.getUsername(),
                user.getNickname(),
                user.getPhone(),
                user.getPhoneHash(),
                user.getEmail(),
                user.getEmailHash(),
                user.getStatus(),
                user.getDelFlag(),
                user.getLastActiveTenantId());
    }
}
