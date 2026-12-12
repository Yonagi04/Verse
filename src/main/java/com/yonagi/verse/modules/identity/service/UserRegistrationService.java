package com.yonagi.verse.modules.identity.service;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.web.dto.UserRegisterReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserRegisterRespDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * 用户注册编排服务，在事务外持有用户名注册分布式锁并委托 {@link UserRegistrationWriter} 提交事务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserRegistrationService {

    private static final long MAX_EMAIL_BIND_COUNT = 3L;
    private static final long REGISTER_LOCK_WAIT_SECONDS = 3L;
    private static final long REGISTER_LOCK_LEASE_SECONDS = 30L;

    private final UserMapper userMapper;
    private final AesUtil aesUtil;
    private final RBloomFilter<String> usernameBloomFilter;
    private final RedissonClient redissonClient;
    private final UserAccountSupport accountSupport;
    private final UserRegistrationWriter registrationWriter;

    public Boolean hasUsername(String username) {
        return usernameBloomFilter.contains(username);
    }

    public UserRegisterRespDTO register(UserRegisterReqDTO requestParam) {
        if (hasUsername(requestParam.getUsername())) {
            throw new ClientException(UserErrorCodeEnum.USERNAME_EXIST);
        }
        long emailBindCount = accountSupport.getEmailBindCount(requestParam.getEmail());
        if (emailBindCount >= MAX_EMAIL_BIND_COUNT) {
            throw new ClientException(UserErrorCodeEnum.EMAIL_BIND_COUNT_EXCEED);
        }
        if (accountSupport.hasPhone(requestParam.getPhone())) {
            throw new ClientException(UserErrorCodeEnum.USER_PHONE_EXIST);
        }

        RLock userRegisterLock = redissonClient.getLock(
                RedisKeyConstant.LOCK_USER_REGISTER_KEY + requestParam.getUsername());
        try {
            if (!userRegisterLock.tryLock(REGISTER_LOCK_WAIT_SECONDS, REGISTER_LOCK_LEASE_SECONDS, TimeUnit.SECONDS)) {
                throw new ClientException(UserErrorCodeEnum.USERNAME_EXIST);
            }
            try {
                // double-check：防止锁外校验与锁内操作之间的竞态窗口
                if (hasUsername(requestParam.getUsername())
                        || userMapper.selectCount(Wrappers.lambdaQuery(UserDO.class)
                                .eq(UserDO::getUsername, requestParam.getUsername())) > 0) {
                    throw new ClientException(UserErrorCodeEnum.USERNAME_EXIST);
                }

                String phoneHash = aesUtil.hashForLookup(requestParam.getPhone());
                String emailHash = aesUtil.hashForLookup(requestParam.getEmail());
                UserDO userDO = registrationWriter.realRegister(requestParam, phoneHash, emailHash);

                UserRegisterRespDTO resp = new UserRegisterRespDTO();
                BeanUtil.copyProperties(userDO, resp);
                return resp;
            } finally {
                if (userRegisterLock.isHeldByCurrentThread()) {
                    userRegisterLock.unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Register lock interrupted for username: {}", requestParam.getUsername(), e);
            throw new ServerException(UserErrorCodeEnum.THREAD_INTERRUPTED);
        }
    }
}
