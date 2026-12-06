package com.yonagi.verse.modules.identity.service;

import com.yonagi.verse.modules.identity.web.dto.ConfirmCloseAccountReqDTO;
import com.yonagi.verse.modules.identity.web.dto.LoginSessionVO;
import com.yonagi.verse.modules.identity.web.dto.PrepareCloseAccountRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserInfoRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserLoginReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserLoginRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserPrivacyRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserPrivacyUpdateReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserRegisterReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserRegisterRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserResetPasswordReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserSendingPhoneCodeReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserUpdatePasswordReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserUpdateReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserVerifyPhoneCodeReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserVerifyPhoneCodeRespDTO;
import com.yonagi.verse.common.cache.NoQueryAccess;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
import com.yonagi.verse.common.cache.QueryCached;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.web.ClientRequestContext;
import com.yonagi.verse.common.async.api.DomainEventPublisher;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.api.UserStatusEnum;
import com.yonagi.verse.common.security.JwtUtil;
import com.yonagi.verse.common.security.UserSecuritySerialized;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.util.DeviceUtil;
import com.yonagi.verse.common.util.GeoIpUtil;
import com.yonagi.verse.common.util.SensitiveUtil;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.entity.UserPrivacyDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserPrivacyMapper;
import com.yonagi.verse.modules.identity.api.AccountClosureSyncParticipant;
import com.yonagi.verse.modules.identity.api.AccountContactChangeListener;
import com.yonagi.verse.modules.identity.api.PersonalTenantProvisioner;
import com.yonagi.verse.modules.identity.api.UserRegistrationWelcomeNotifier;

import lombok.RequiredArgsConstructor;
import com.alibaba.fastjson2.JSON;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import static com.yonagi.verse.common.cache.QueryCacheTtl.*;
import static com.yonagi.verse.common.constant.RedisKeyConstant.*;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/05/18 19:40
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UserService {

    private static final String CLOSE_ACCOUNT_WARNING_DESCRIPTION = "注销后将永久删除您的账号及相关数据，该操作不可恢复。";
    private static final List<String> CLOSE_ACCOUNT_WARNING_TIPS = List.of(
            "账号将无法登录 Verse",
            "您将退出所有租户",
            "个人租户及仅有您一人的团体租户将被删除",
            "您创建的 API Key 将全部失效",
            "您注册的 LLM Service 将停止提供服务",
            "历史 Token 统计数据将被清除"
    );
    private static final String CLOSED_ACCOUNT_LOGIN_WARNING = "您的账号已于%s申请并完成了注销，感谢您使用 Verse，祝您生活愉快！";
    private static final DateTimeFormatter CANCEL_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy年MM月dd日");
    private static final String WELCOME_MESSAGE_TITLE = "欢迎使用 Verse！";
    private static final String WELCOME_MESSAGE_CONTENT = "你好, %s！欢迎使用 Verse！";
    private static final List<String> LOGIN_RESULTS = List.of("成功", "失败");
    private static final List<String> LOGIN_FAIL_REASON = List.of("密码错误", "被封禁用户尝试登录", "已注销用户尝试登录");

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final List<AccountContactChangeListener> contactChangeListeners;
    private final AesUtil aesUtil;
    private final PersonalTenantProvisioner personalTenantProvisioner;
    private final UserRegistrationWelcomeNotifier welcomeNotifier;
    private final List<AccountClosureSyncParticipant> accountClosureParticipants;
    private final LoginDeviceService loginDeviceService;
    private final JwtUtil jwtUtil;
    private final StringRedisTemplate stringRedisTemplate;
    private final RBloomFilter<String> usernameBloomFilter;
    private final RedissonClient redissonClient;
    private final GeoIpUtil geoIpUtil;
    private final UserPrivacyMapper userPrivacyMapper;
    private final DomainEventPublisher domainEventPublisher;
    private final UserLoginSessionService loginSessions;
    private final EmailQuotaService emailQuota;
    private final com.yonagi.verse.modules.identity.infra.mapper.UserSecurityGuardMapper securityGuards;
    private final com.yonagi.verse.modules.identity.infra.mapper.ExternalIdentityMapper externalIdentities;
    private final com.yonagi.verse.modules.identity.infra.mapper.UserExternalBindingMapper externalBindings;
    private final com.yonagi.verse.common.async.api.ReliableDomainEventPublisher reliableEvents;
    private final com.yonagi.verse.common.security.UserSecurityLocks securityLocks;
    private final VerificationSmsService verificationSms;
    private final VerificationCodeStore verificationCodes;
    private final PasswordResetCredentialStore resetCredentials;

    @Lazy
    @Autowired
    private UserService self;
    @Autowired
    private AvatarService avatarService;

    @Value("${verse.s3.base-url}")
    private String s3BaseUrl;

    @Value("${verse.s3.bucket}")
    private String bucket;

    public Boolean hasUsername(String username) {
        return usernameBloomFilter.contains(username);
    }

    public UserRegisterRespDTO register(UserRegisterReqDTO requestParam) {
        if (hasUsername(requestParam.getUsername())) {
            throw new ClientException(UserErrorCodeEnum.USERNAME_EXIST);
        }
        long emailBindCount = getEmailBindCount(requestParam.getEmail());
        if (emailBindCount >= 3) {
            throw new ClientException(UserErrorCodeEnum.EMAIL_BIND_COUNT_EXCEED);
        }
        if (hasPhone(requestParam.getPhone())) {
            throw new ClientException(UserErrorCodeEnum.USER_PHONE_EXIST);
        }

        RLock userRegisterLock = redissonClient.getLock(RedisKeyConstant.LOCK_USER_REGISTER_KEY + requestParam.getUsername());

        try {
            if (userRegisterLock.tryLock(3, 30, TimeUnit.SECONDS)) {
                try {
                    // double-check：防止锁外校验与锁内操作之间的竞态窗口
                    if (hasUsername(requestParam.getUsername())
                            || userMapper.selectCount(Wrappers.lambdaQuery(UserDO.class)
                                    .eq(UserDO::getUsername, requestParam.getUsername())) > 0) {
                        throw new ClientException(UserErrorCodeEnum.USERNAME_EXIST);
                    }

                    String phoneHash = aesUtil.hashForLookup(requestParam.getPhone());
                    String emailHash = aesUtil.hashForLookup(requestParam.getEmail());
                    // 通过代理调用以触发 @Transactional
                    UserDO userDO = self.realRegister(requestParam, phoneHash, emailHash);

                    UserRegisterRespDTO resp = new UserRegisterRespDTO();
                    BeanUtil.copyProperties(userDO, resp);
                    return resp;
                } finally {
                    userRegisterLock.unlock();
                }
            } else {
                throw new ClientException(UserErrorCodeEnum.USERNAME_EXIST);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Register lock interrupted for username: {}", requestParam.getUsername(), e);
            throw new ServerException(UserErrorCodeEnum.THREAD_INTERRUPTED);
        }
    }

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public UserDO realRegister(UserRegisterReqDTO requestParam, String phoneHash, String emailHash) {
        emailQuota.lock(emailHash);
        emailQuota.check(emailHash);
        if (userMapper.selectCount(Wrappers.lambdaQuery(UserDO.class).eq(UserDO::getUsername, requestParam.getUsername())) > 0)
            throw new ClientException(UserErrorCodeEnum.USERNAME_EXIST);
        if (userMapper.selectCount(Wrappers.lambdaQuery(UserDO.class).eq(UserDO::getPhoneHash, phoneHash)) > 0)
            throw new ClientException(UserErrorCodeEnum.USER_PHONE_EXIST);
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
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    public void afterCommit() {
                        try {
                            usernameBloomFilter.add(userDO.getUsername());
                            stringRedisTemplate.opsForSet().add(RedisKeyConstant.USER_PHONE_KEY + phoneHash, userId.toString());
                            stringRedisTemplate.opsForSet().add(RedisKeyConstant.USER_EMAIL_COUNT_KEY + emailHash, userId.toString());
                        } catch (RuntimeException e) { log.warn("注册缓存更新失败，使用数据库兜底: userId={}", userId); }
                    }
                });

        return userDO;
    }

    public UserLoginRespDTO login(UserLoginReqDTO requestParam, ClientRequestContext clientContext) {
        // 提前解析设备信息
        ClientRequestContext effectiveClient = clientContext == null ? ClientRequestContext.empty() : clientContext;
        String userAgent = effectiveClient.userAgent();
        String ip = effectiveClient.clientIp();
        String deviceName = DeviceUtil.parseDeviceName(userAgent);
        String region = geoIpUtil.lookupRegion(ip);
        String deviceId = DeviceUtil.generateDeviceId(userAgent, ip);

        LambdaQueryWrapper<UserDO> queryWrapper = Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getUsername, requestParam.getUsername());
        UserDO userDO = userMapper.selectOne(queryWrapper);
        if (userDO == null) {
            String hashedInput = aesUtil.hashForLookup(requestParam.getUsername());
            LambdaQueryWrapper<UserDO> phoneQueryWrapper = Wrappers.lambdaQuery(UserDO.class)
                    .eq(UserDO::getPhoneHash, hashedInput);
            UserDO phoneQueryUserDO = userMapper.selectOne(phoneQueryWrapper);
            if (phoneQueryUserDO == null) {
                throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
            }
            log.debug("User logged in via phone fallback, userId: {}", phoneQueryUserDO.getUserId());
            userDO = phoneQueryUserDO;
        }
        if (userDO.getStatus() == null || userDO.getStatus().equals(UserStatusEnum.USER_STATUS_DISABLED.getStatusCode())) {
            publishLoginLog(userDO.getUserId(), deviceId, deviceName, ip, region,
                    LOGIN_RESULTS.get(1), LOGIN_FAIL_REASON.get(1));
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_BANNED);
        } else if (userDO.getStatus().equals(UserStatusEnum.USER_STATUS_CLOSED.getStatusCode())) {
            String cancelTime = userDO.getCancelTime() != null
                    ? CANCEL_TIME_FORMATTER.format(userDO.getCancelTime().toInstant().atZone(ZoneId.systemDefault()))
                    : "较早前";
            String message = String.format(CLOSED_ACCOUNT_LOGIN_WARNING, cancelTime);
            publishLoginLog(userDO.getUserId(), deviceId, deviceName, ip, region,
                    LOGIN_RESULTS.get(1), LOGIN_FAIL_REASON.get(2));
            throw new ClientException(message, UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }
        if (!passwordEncoder.matches(requestParam.getPassword(), userDO.getPassword())) {
            publishLoginLog(userDO.getUserId(), deviceId, deviceName, ip, region,
                    LOGIN_RESULTS.get(1), LOGIN_FAIL_REASON.getFirst());
            throw new ClientException(UserErrorCodeEnum.PASSWORD_ERROR);
        }

        return loginSessions.create(userDO, "PASSWORD", effectiveClient);
    }

    @QueryCached(name = "UserServiceImpl.getCurrentUser", keyPrefix = USER_PROFILE_KEY, seconds = HOURS_6, access = NoQueryAccess.class,
            tables = {"t_user", "t_user_privacy"})
    public UserRespDTO getCurrentUser(Long userId, boolean mask) {
        // 查询隐私设置
        UserPrivacyDO privacy = userPrivacyMapper.selectOne(Wrappers.lambdaQuery(UserPrivacyDO.class)
                .eq(UserPrivacyDO::getUserId, userId));

        UserDO userDO = queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        // 解密敏感字段
        userDO.setEmail(aesUtil.decrypt(userDO.getEmail()));
        userDO.setPhone(aesUtil.decrypt(userDO.getPhone()));

        UserRespDTO result = new UserRespDTO();
        BeanUtil.copyProperties(userDO, result);
        result.setAvatar(userDO.getAvatar() != null ? s3BaseUrl + "/" + bucket + "/" + userDO.getAvatar() : null);
        result.setBio(userDO.getBio());
        result.setRegion(userDO.getRegion());
        result.setTimezone(userDO.getTimezone());
        result.setPrivacy(UserPrivacyRespDTO.builder()
                .showBio(privacy != null && privacy.getShowBio() == 1)
                .showRegion(privacy != null && privacy.getShowRegion() == 1)
                .showTimezone(privacy != null && privacy.getShowTimezone() == 1)
                .build());

        if (mask) {
            result.setPhone(SensitiveUtil.maskPhone(result.getPhone()));
            result.setEmail(SensitiveUtil.maskEmail(result.getEmail()));
        }
        return result;
    }

    @QueryCached(name = "UserServiceImpl.getUserInfo", keyPrefix = USER_PUBLIC_PROFILE_KEY, seconds = HOURS_6, access = NoQueryAccess.class,
            tables = {"t_user", "t_user_privacy"})
    public UserInfoRespDTO getUserInfo(Long userId) {
        UserDO userDO = queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        UserPrivacyDO privacy = userPrivacyMapper.selectOne(Wrappers.lambdaQuery(UserPrivacyDO.class)
                .eq(UserPrivacyDO::getUserId, userId));

        UserInfoRespDTO result = new UserInfoRespDTO();
        BeanUtil.copyProperties(userDO, result);
        result.setAvatar(userDO.getAvatar() != null ? s3BaseUrl + "/" + bucket + "/" + userDO.getAvatar() : null);
        if (privacy == null || privacy.getShowBio() == 0) {
            result.setBio(null);
        }
        if (privacy == null || privacy.getShowRegion() == 0) {
            result.setRegion(null);
        }
        if (privacy == null || privacy.getShowTimezone() == 0) {
            result.setTimezone(null);
        }
        return result;
    }

    @UserSecuritySerialized
    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Boolean updateProfile(Long userId, UserUpdateReqDTO requestParam) {
        securityGuards.ensure(userId);
        securityGuards.lock(userId);
        // 查询当前用户记录，用于判断邮箱/手机号是否变更
        UserDO currentUser = queryActiveUserFromUserId(userId);
        if (currentUser == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }

        // 解密当前值用于比对
        String oldEmail = aesUtil.decrypt(currentUser.getEmail());
        String oldEmailHash = currentUser.getEmailHash();
        String oldPhone = aesUtil.decrypt(currentUser.getPhone());
        String newEmail = requestParam.getEmail();
        String newPhone = requestParam.getPhone();
        boolean emailChanged = !newEmail.equals(oldEmail);
        boolean phoneChanged = !newPhone.equals(oldPhone);

        emailQuota.lock(oldEmailHash, aesUtil.hashForLookup(newEmail));
        securityGuards.lockUser(userId);

        // 邮箱变更时，校验新邮箱绑定数是否已达上限
        if (emailChanged) {
            Long emailBindCount = getEmailBindCount(newEmail);
            if (emailBindCount >= 3) {
                throw new ClientException(UserErrorCodeEnum.EMAIL_BIND_COUNT_EXCEED);
            }
        }
        LambdaUpdateWrapper<UserDO> updateWrapper = Wrappers.lambdaUpdate(UserDO.class)
                .eq(UserDO::getUserId, userId);

        // 处理昵称
        if (StrUtil.isNotBlank(requestParam.getNickname())) {
            updateWrapper.set(UserDO::getNickname, requestParam.getNickname());
        } else if (requestParam.getNickname() != null) {
            // 显式传入空字符串视为清空昵称
            updateWrapper.set(UserDO::getNickname, null);
        }

        // 处理邮箱变更
        if (emailChanged) {
            String encryptedEmail = aesUtil.encrypt(newEmail);
            String newEmailHash = aesUtil.hashForLookup(newEmail);
            updateWrapper.set(UserDO::getEmail, encryptedEmail);
            updateWrapper.set(UserDO::getEmailHash, newEmailHash);
        }

        // 处理手机号变更
        if (phoneChanged) {
            String encryptedPhone = aesUtil.encrypt(newPhone);
            String newPhoneHash = aesUtil.hashForLookup(newPhone);
            updateWrapper.set(UserDO::getPhone, encryptedPhone);
            updateWrapper.set(UserDO::getPhoneHash, newPhoneHash);
        }

        // 处理简介
        if (StrUtil.isNotBlank(requestParam.getBio())) {
            updateWrapper.set(UserDO::getBio, requestParam.getBio());
        } else if (requestParam.getBio() != null) {
            updateWrapper.set(UserDO::getBio, null);
        }
        // 处理地区
        if (StrUtil.isNotBlank(requestParam.getRegion())) {
            updateWrapper.set(UserDO::getRegion, requestParam.getRegion());
        } else if (requestParam.getRegion() != null) {
            updateWrapper.set(UserDO::getRegion, null);
        }
        // 处理时区
        if (StrUtil.isNotBlank(requestParam.getTimezone())) {
            updateWrapper.set(UserDO::getTimezone, requestParam.getTimezone());
        } else if (requestParam.getTimezone() != null) {
            updateWrapper.set(UserDO::getTimezone, null);
        }

        int update = userMapper.update(null, updateWrapper);
        if (contactChangeListeners != null) {
            for (AccountContactChangeListener listener : contactChangeListeners) {
                listener.onContactsChanged(userId, phoneChanged, emailChanged);
            }
        }
        if (update < 0) {
            log.error("Failed to update user profile: userId={}, affectedRows={}", userId, update);
            throw new ServerException(UserErrorCodeEnum.USER_UPDATE_ERROR);
        }

        // DB 更新成功后，删除用户信息缓存
        stringRedisTemplate.delete(RedisKeyConstant.USER_PROFILE_KEY + userId);
        stringRedisTemplate.delete(RedisKeyConstant.USER_PUBLIC_PROFILE_KEY + userId);

        // 邮箱变更时，维护 Redis Set：旧邮箱移除绑定，新邮箱添加绑定
        if (emailChanged) {
            String newEmailHash = aesUtil.hashForLookup(newEmail);
            stringRedisTemplate.opsForSet().remove(RedisKeyConstant.USER_EMAIL_COUNT_KEY + oldEmailHash,
                    userId.toString());
            stringRedisTemplate.opsForSet().add(RedisKeyConstant.USER_EMAIL_COUNT_KEY + newEmailHash,
                    userId.toString());
        }
        // 手机号变更时，维护 Redis Set：旧手机号移除，新手机号添加
        if (phoneChanged) {
            String newPhoneHash = aesUtil.hashForLookup(newPhone);
            String oldPhoneHash = aesUtil.hashForLookup(oldPhone);
            stringRedisTemplate.opsForSet().remove(RedisKeyConstant.USER_PHONE_KEY + oldPhoneHash,
                    userId.toString());
            stringRedisTemplate.opsForSet().add(RedisKeyConstant.USER_PHONE_KEY + newPhoneHash,
                    userId.toString());
        }

        return true;
    }

    @UserSecuritySerialized
    public Boolean logout(Long userId) {
        loginSessions.revokeCurrent(userId).ifPresent(deviceId -> loginDeviceService.logoutDevice(userId, deviceId));
        return true;
    }

    @UserSecuritySerialized
    @Transactional(rollbackFor = Exception.class)
    public Boolean updatePassword(Long userId, UserUpdatePasswordReqDTO requestParam) {
        securityGuards.ensure(userId);
        securityGuards.lock(userId);
        UserDO userDO = queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        if (!passwordEncoder.matches(requestParam.getOldPassword(), userDO.getPassword())) {
            throw new ClientException(UserErrorCodeEnum.PASSWORD_ERROR_FOR_RESET);
        }
        if (passwordEncoder.matches(requestParam.getPassword(), userDO.getPassword())) {
            throw new ClientException(UserErrorCodeEnum.PASSWORD_MATCHED);
        }
        String encodedNewPassword = passwordEncoder.encode(requestParam.getPassword());
        requestParam.setPassword(encodedNewPassword);
        LambdaUpdateWrapper<UserDO> updateWrapper = Wrappers.lambdaUpdate(UserDO.class)
                .eq(UserDO::getUserId, userId);
        int update = userMapper.update(BeanUtil.toBean(requestParam, UserDO.class), updateWrapper);
        if (update > 0) securityGuards.invalidate(userId);
        return update > 0;
    }

    public Boolean sendingPhoneCode(UserSendingPhoneCodeReqDTO requestParam) {
        if (!hasPhone(requestParam.getPhone())) {
            throw new ClientException(UserErrorCodeEnum.USER_PHONE_NOT_EXIST);
        }
        return verificationSms.sendPasswordReset(requestParam.getPhone());
    }

    public UserVerifyPhoneCodeRespDTO verifyCode(UserVerifyPhoneCodeReqDTO requestParam) {
        String phoneHash = aesUtil.hashForLookup(requestParam.getPhone());
        String token = jwtUtil.generateResetPasswordToken(requestParam.getPhone(), requestParam.getCode());
        String tokenHash = DigestUtil.md5Hex(token);
        verificationCodes.verifyPasswordResetCode(phoneHash, requestParam.getCode(), tokenHash);
        UserVerifyPhoneCodeRespDTO resp = new UserVerifyPhoneCodeRespDTO();
        resp.setToken(token);
        return resp;
    }

    public Boolean resetPassword(UserResetPasswordReqDTO requestParam) {
        String phoneHash = aesUtil.hashForLookup(requestParam.getPhone());
        String tokenHash = DigestUtil.md5Hex(requestParam.getToken());
        LambdaQueryWrapper<UserDO> queryWrapper = Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getPhoneHash, phoneHash)
                .eq(UserDO::getDelFlag, 0);
        UserDO userDO = userMapper.selectOne(queryWrapper);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        return securityLocks.withUser(userDO.getUserId(), () -> self.resetPasswordCore(
                userDO.getUserId(), phoneHash, tokenHash, requestParam.getPassword()));
    }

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
        int updated = userMapper.update(Wrappers.lambdaUpdate(UserDO.class).eq(UserDO::getUserId, userId)
                .eq(UserDO::getPhoneHash, phoneHash).eq(UserDO::getDelFlag, 0)
                .eq(UserDO::getStatus, UserStatusEnum.USER_STATUS_ACTIVE.getStatusCode())
                .set(UserDO::getPassword, passwordEncoder.encode(password)));
        if (updated != 1) throw new ServerException(UserErrorCodeEnum.USER_UPDATE_ERROR);
        securityGuards.invalidate(userId);
        logoutAllDevices(userId);
        return true;
    }

    public PrepareCloseAccountRespDTO prepareCloseAccount(Long userId) {
        UserDO userDO = queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        validateAccountClosureHandover(userId);
        PrepareCloseAccountRespDTO resp = new PrepareCloseAccountRespDTO();
        resp.setWarningDescription(CLOSE_ACCOUNT_WARNING_DESCRIPTION);
        resp.setWarningTips(CLOSE_ACCOUNT_WARNING_TIPS);
        return resp;
    }

    public Boolean closeAccountSendCode(Long userId) {
        UserDO userDO = queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        validateAccountClosureHandover(userId);
        return verificationSms.sendAccountClosure(userId, aesUtil.decrypt(userDO.getPhone()));
    }

    @UserSecuritySerialized
    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Boolean confirmCloseAccount(Long userId, ConfirmCloseAccountReqDTO requestParam) {
        // 与加入流程保持租户锁在用户锁之前，锁一直持有至注销和租户停用一起提交。
        List<AccountClosureSyncParticipant> participants = sortedClosureParticipants();
        List<Object> lockTokens = new java.util.ArrayList<>(participants.size());
        for (AccountClosureSyncParticipant participant : participants) {
            lockTokens.add(participant.lockBeforeUserLock(userId));
        }
        securityGuards.ensure(userId); securityGuards.lock(userId);
        // 注销与绑定共用身份锁序，删除当前关系并释放外部身份名额。
        var bindings = externalBindings.selectList(Wrappers.lambdaQuery(com.yonagi.verse.modules.identity.infra.entity.UserExternalBindingDO.class)
                .eq(com.yonagi.verse.modules.identity.infra.entity.UserExternalBindingDO::getUserId, userId));
        bindings.stream().map(com.yonagi.verse.modules.identity.infra.entity.UserExternalBindingDO::getExternalIdentityId).distinct().sorted()
                .forEach(externalIdentities::lock);
        UserDO userDO = queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }

        emailQuota.lock(userDO.getEmailHash());
        securityGuards.lockUser(userId);

        // 锁范围变化时要求重试，不在用户锁后补拿租户锁；角色和人数仍实时复核。
        validateAccountClosureHandover(userId);
        for (int i = 0; i < participants.size(); i++) {
            participants.get(i).validateAfterUserLock(userId, lockTokens.get(i));
        }

        // 验证验证码是否正确
        String codeKey = RedisKeyConstant.USER_CLOSE_ACCOUNT_SENDING_CODE_KEY + userId;
        String storedCode = stringRedisTemplate.opsForValue().get(codeKey);
        if (storedCode == null || !storedCode.equals(requestParam.getCode())) {
            throw new ClientException(UserErrorCodeEnum.USER_PHONE_CODE_ERROR);
        }
        stringRedisTemplate.delete(codeKey);

        // 注销账号，设置状态为2，del flag为1
        // phone_hash 和 email_hash 添加后缀以释放原始值供新用户使用（数据库有唯一约束）
        // 更新 cancelTime 为当前时间
        String closedSuffix = ":" + userId;
        LambdaUpdateWrapper<UserDO> updateWrapper = Wrappers.lambdaUpdate(UserDO.class)
                .eq(UserDO::getUserId, userId)
                .set(UserDO::getStatus, UserStatusEnum.USER_STATUS_CLOSED.getStatusCode())
                .set(UserDO::getPhoneHash, userDO.getPhoneHash() + closedSuffix)
                .set(UserDO::getEmailHash, userDO.getEmailHash() + closedSuffix)
                .set(UserDO::getCancelTime, new Date())
                .set(UserDO::getDelFlag, 1);
        int update = userMapper.update(updateWrapper);
        if (update < 1) {
            log.error("Failed to close account for userId: {}", userId);
            throw new ServerException(UserErrorCodeEnum.USER_CLOSE_ACCOUNT_ERROR);
        }

        for (var binding : bindings) {
            var identity = externalIdentities.selectById(binding.getExternalIdentityId());
            identity.setBindingVersion(identity.getBindingVersion() + 1);
            externalIdentities.updateById(identity);
            externalBindings.deleteById(binding.getId());
            securityGuards.audit(java.util.UUID.randomUUID().toString().replace("-", ""), "CLOSE", binding.getProvider(),
                    userId, identity.getId(), binding.getId(), null, null, "UNBOUND");
        }
        securityGuards.invalidate(userId);

        // 提交前同步停用锁定租户并冻结个人公开资源，不能等待异步消息才生效。
        for (int i = 0; i < participants.size(); i++) {
            participants.get(i).onAccountClosedInTx(userId, lockTokens.get(i));
        }

        // 清理任务与注销状态原子提交；Broker 故障由现有 Outbox Relay 重试。
        reliableEvents.publish(com.yonagi.verse.modules.identity.api.UserClosedEvent.initial(userId), 0L);

        // 删除用户缓存
        stringRedisTemplate.delete(RedisKeyConstant.USER_PROFILE_KEY + userId);
        stringRedisTemplate.delete(RedisKeyConstant.USER_PUBLIC_PROFILE_KEY + userId);
        // 释放手机号绑定
        String phoneHash = userDO.getPhoneHash();
        if (phoneHash != null) {
            stringRedisTemplate.opsForSet().remove(RedisKeyConstant.USER_PHONE_KEY + phoneHash,
                    userId.toString());
        }
        // 释放邮箱绑定
        String emailHash = userDO.getEmailHash();
        if (emailHash != null) {
            stringRedisTemplate.opsForSet().remove(RedisKeyConstant.USER_EMAIL_COUNT_KEY + emailHash,
                    userId.toString());
        }
        // 删除用户所有设备登录会话
        logoutAllDevices(userId);

        return Boolean.TRUE;
    }

    public String uploadAvatar(Long userId, MultipartFile file) {
        String avatarUrl = avatarService.uploadAvatar(userId, file);
        stringRedisTemplate.delete(RedisKeyConstant.USER_PROFILE_KEY + userId);
        stringRedisTemplate.delete(RedisKeyConstant.USER_PUBLIC_PROFILE_KEY + userId);
        return avatarUrl;
    }

    @Transactional(rollbackFor = Exception.class)
    public Boolean updatePrivacy(Long userId, UserPrivacyUpdateReqDTO requestParam) {
        LambdaUpdateWrapper<UserPrivacyDO> updateWrapper = Wrappers.lambdaUpdate(UserPrivacyDO.class)
                .eq(UserPrivacyDO::getUserId, userId)
                .set(UserPrivacyDO::getShowBio, requestParam.getShowBio() ? 1 : 0)
                .set(UserPrivacyDO::getShowTimezone, requestParam.getShowTimezone() ? 1 : 0)
                .set(UserPrivacyDO::getShowRegion, requestParam.getShowRegion() ? 1 : 0);
        int update = userPrivacyMapper.update(updateWrapper);
        if (update < 0) {
            throw new ServerException(UserErrorCodeEnum.USER_PRIVACY_UPDATE_ERROR);
        } else if (update == 0) {
            UserPrivacyDO userPrivacyDO = UserPrivacyDO.builder()
                    .userId(userId)
                    .showBio(requestParam.getShowBio() ? 1 : 0)
                    .showTimezone(requestParam.getShowTimezone() ? 1 : 0)
                    .showRegion(requestParam.getShowRegion() ? 1 : 0)
                    .createTime(new Date())
                    .build();
            userPrivacyMapper.insert(userPrivacyDO);
        }
        // DB 更新成功后，删除用户信息缓存
        stringRedisTemplate.delete(RedisKeyConstant.USER_PROFILE_KEY + userId);
        stringRedisTemplate.delete(RedisKeyConstant.USER_PUBLIC_PROFILE_KEY + userId);
        return Boolean.TRUE;
    }

    private void validateAccountClosureHandover(Long userId) {
        List<String> tenants = sortedClosureParticipants().stream()
                .flatMap(participant -> participant.listBlockingTeamNames(userId).stream())
                .toList();
        if (!tenants.isEmpty()) {
            throw new ClientException("您仍担任以下团体租户的超级管理员，请先完成租户交接后再注销："
                    + String.join("、", tenants), UserErrorCodeEnum.USER_TEAM_TENANT_HANDOVER_REQUIRED);
        }
    }

    private List<AccountClosureSyncParticipant> sortedClosureParticipants() {
        if (accountClosureParticipants == null || accountClosureParticipants.isEmpty()) {
            return List.of();
        }
        return accountClosureParticipants.stream()
                .sorted(java.util.Comparator.comparingInt(AccountClosureSyncParticipant::order))
                .toList();
    }

    private Long getEmailBindCount(String email) {
        String emailHash = aesUtil.hashForLookup(email);
        return securityGuards.emailCount(emailHash);
    }

    private Boolean hasPhone(String phone) {
        String phoneHash = aesUtil.hashForLookup(phone);
        return userMapper.selectCount(Wrappers.lambdaQuery(UserDO.class).eq(UserDO::getPhoneHash, phoneHash)) > 0;
    }

    private UserDO queryActiveUserFromUserId(Long userId) {
        LambdaQueryWrapper<UserDO> queryWrapper = Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getUserId, userId)
                .eq(UserDO::getDelFlag, 0)
                .eq(UserDO::getStatus, UserStatusEnum.USER_STATUS_ACTIVE.getStatusCode());
        return userMapper.selectOne(queryWrapper);
    }

    private void logoutAllDevices(Long userId) {
        String hashKey = RedisKeyConstant.USER_DEVICES_KEY + userId;
        Map<Object, Object> sessions = stringRedisTemplate.opsForHash().entries(hashKey);
        for (Object sessionJson : sessions.values()) {
            LoginSessionVO session = JSON.parseObject(sessionJson.toString(), LoginSessionVO.class);
            String tokenHash = DigestUtil.md5Hex(session.getToken());
            stringRedisTemplate.delete(RedisKeyConstant.USER_LOGIN_TOKEN_KEY + tokenHash);
        }
        stringRedisTemplate.delete(hashKey);
        loginDeviceService.logoutAllDevice(userId);
    }

    private void publishLoginLog(Long userId, String deviceId, String deviceName, String ip,
                                 String region, String result, String failReason) {
        LoginLogEvent event = new LoginLogEvent();
        event.setUserId(userId);
        event.setDeviceId(deviceId);
        event.setDeviceName(deviceName);
        event.setIp(ip);
        event.setRegion(region);
        event.setResult(result);
        event.setFailReason(failReason);
        event.setLoginTime(new Date());
        event.setKey(String.valueOf(userId));
        domainEventPublisher.publish(event);
    }
}
