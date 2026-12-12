package com.yonagi.verse.modules.identity.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.api.UserStatusEnum;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserSecurityGuardMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;

/**
 * 密码重置事务执行器，由 {@link UserPasswordService} 在持有用户安全锁后调用，消除同类自注入代理。
 */
@Service
@RequiredArgsConstructor
public class UserPasswordResetExecutor {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final UserSecurityGuardMapper securityGuards;
    private final PasswordResetCredentialStore resetCredentials;
    private final UserAccountSupport accountSupport;

    @Transactional(rollbackFor = Exception.class)
    public Boolean resetPasswordCore(Long userId, String phoneHash, String tokenHash, String password) {
        securityGuards.ensure(userId);
        securityGuards.lock(userId);
        UserDO user = securityGuards.lockUser(userId);
        if (user == null || !Integer.valueOf(0).equals(user.getDelFlag())
                || !UserStatusEnum.USER_STATUS_ACTIVE.getStatusCode().equals(user.getStatus())
                || !Objects.equals(phoneHash, user.getPhoneHash())) {
            throw new ClientException(UserErrorCodeEnum.USER_RESET_PASSWORD_FAIL);
        }
        // Redis 与 SQL 不能一起提交：先消费，后续回滚或提交结果不确定时都不恢复授权。
        resetCredentials.consume(phoneHash, tokenHash);
        int updated = userMapper.update(Wrappers.lambdaUpdate(UserDO.class)
                .eq(UserDO::getUserId, userId)
                .eq(UserDO::getPhoneHash, phoneHash)
                .eq(UserDO::getDelFlag, 0)
                .eq(UserDO::getStatus, UserStatusEnum.USER_STATUS_ACTIVE.getStatusCode())
                .set(UserDO::getPassword, passwordEncoder.encode(password)));
        if (updated != 1) {
            throw new ServerException(UserErrorCodeEnum.USER_UPDATE_ERROR);
        }
        securityGuards.invalidate(userId);
        accountSupport.logoutAllDevices(userId);
        return true;
    }
}
