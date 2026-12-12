package com.yonagi.verse.modules.identity.service;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.identity.api.PersonalTenantProvisioner;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.api.UserRegistrationWelcomeNotifier;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.entity.UserPrivacyDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserPrivacyMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserSecurityGuardMapper;
import com.yonagi.verse.modules.identity.web.dto.UserRegisterReqDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBloomFilter;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 用户注册事务写入协作者，供本地注册编排与外部账号注册共享，彻底消除同类事务自调用。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserRegistrationWriter {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final AesUtil aesUtil;
    private final PersonalTenantProvisioner personalTenantProvisioner;
    private final UserRegistrationWelcomeNotifier welcomeNotifier;
    private final StringRedisTemplate stringRedisTemplate;
    private final RBloomFilter<String> usernameBloomFilter;
    private final UserPrivacyMapper userPrivacyMapper;
    private final EmailQuotaService emailQuota;
    private final UserSecurityGuardMapper securityGuards;

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public UserDO realRegister(UserRegisterReqDTO requestParam, String phoneHash, String emailHash) {
        emailQuota.lock(emailHash);
        emailQuota.check(emailHash);
        if (userMapper.selectCount(Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getUsername, requestParam.getUsername())) > 0) {
            throw new ClientException(UserErrorCodeEnum.USERNAME_EXIST);
        }
        if (userMapper.selectCount(Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getPhoneHash, phoneHash)) > 0) {
            throw new ClientException(UserErrorCodeEnum.USER_PHONE_EXIST);
        }
        Long userId = SnowflakeIdUtil.nextId();
        String encodedPassword = passwordEncoder.encode(requestParam.getPassword());

        String encryptedEmail = aesUtil.encrypt(requestParam.getEmail());
        String encryptedPhone = aesUtil.encrypt(requestParam.getPhone());

        UserDO userDO = new UserDO();
        userDO.setUsername(requestParam.getUsername());
        userDO.setNickname(requestParam.getNickname());
        // 昵称默认使用用户名
        if (userDO.getNickname() == null || StrUtil.isBlank(userDO.getNickname())) {
            userDO.setNickname(requestParam.getUsername());
        }
        userDO.setUserId(userId);
        userDO.setPassword(encodedPassword);
        userDO.setEmail(encryptedEmail);
        userDO.setEmailHash(emailHash);
        userDO.setPhone(encryptedPhone);
        userDO.setPhoneHash(phoneHash);
        userDO.setStatus(1);

        int inserted = userMapper.insert(userDO);
        if (inserted < 1) {
            throw new ServerException(UserErrorCodeEnum.USER_SAVED_ERROR);
        }
        securityGuards.ensure(userId);

        Long tenantId = personalTenantProvisioner.createPersonalTenant(userId,
                requestParam.getUsername() + "的个人租户");

        LambdaUpdateWrapper<UserDO> updateWrapper = Wrappers.lambdaUpdate(UserDO.class)
                .eq(UserDO::getUserId, userId)
                .set(UserDO::getLastActiveTenantId, tenantId);
        userMapper.update(updateWrapper);

        // 注册完成的用户新建隐私设置
        UserPrivacyDO userPrivacyDO = UserPrivacyDO.builder()
                .userId(userId)
                .showRegion(1)
                .showTimezone(1)
                .showBio(1)
                .build();
        int insert = userPrivacyMapper.insert(userPrivacyDO);
        if (insert < 1) {
            throw new ServerException(UserErrorCodeEnum.USER_SAVED_ERROR);
        }

        // 给注册完的用户异步推送一条系统通知（事务提交后投递）
        if (welcomeNotifier != null) {
            welcomeNotifier.notifyUserRegistered(userId, userDO.getNickname(), tenantId);
        }
        // 缓存不是注册成功的前提，提交后失败由数据库查询兜底。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    usernameBloomFilter.add(userDO.getUsername());
                    stringRedisTemplate.opsForSet().add(
                            RedisKeyConstant.USER_PHONE_KEY + phoneHash, userId.toString());
                    stringRedisTemplate.opsForSet().add(
                            RedisKeyConstant.USER_EMAIL_COUNT_KEY + emailHash, userId.toString());
                } catch (RuntimeException e) {
                    log.warn("注册缓存更新失败，使用数据库兜底: userId={}", userId);
                }
            }
        });

        return userDO;
    }
}
