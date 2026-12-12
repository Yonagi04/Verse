package com.yonagi.verse.modules.identity.service;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.cache.NoQueryAccess;
import com.yonagi.verse.common.cache.QueryCacheTtl;
import com.yonagi.verse.common.cache.QueryCached;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserSecuritySerialized;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.util.SensitiveUtil;
import com.yonagi.verse.modules.identity.api.AccountContactChangeListener;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.entity.UserPrivacyDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserPrivacyMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserSecurityGuardMapper;
import com.yonagi.verse.modules.identity.web.dto.UserInfoRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserPrivacyRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserPrivacyUpdateReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserUpdateReqDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.Date;
import java.util.List;

/**
 * 用户资料查询、资料更新、头像上传与隐私配置服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserProfileService {

    private static final long MAX_EMAIL_BIND_COUNT = 3L;

    private final UserMapper userMapper;
    private final UserPrivacyMapper userPrivacyMapper;
    private final AesUtil aesUtil;
    private final UserSecurityGuardMapper securityGuards;
    private final EmailQuotaService emailQuota;
    private final List<AccountContactChangeListener> contactChangeListeners;
    private final StringRedisTemplate stringRedisTemplate;
    private final AvatarService avatarService;
    private final UserAccountSupport accountSupport;

    @QueryCached(name = "UserServiceImpl.getCurrentUser",
            keyPrefix = RedisKeyConstant.USER_PROFILE_KEY,
            seconds = QueryCacheTtl.HOURS_6,
            access = NoQueryAccess.class,
            tables = {"t_user", "t_user_privacy"})
    public UserRespDTO getCurrentUser(Long userId, boolean mask) {
        UserPrivacyDO privacy = userPrivacyMapper.selectOne(Wrappers.lambdaQuery(UserPrivacyDO.class)
                .eq(UserPrivacyDO::getUserId, userId));

        UserDO userDO = accountSupport.queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        userDO.setEmail(aesUtil.decrypt(userDO.getEmail()));
        userDO.setPhone(aesUtil.decrypt(userDO.getPhone()));

        UserRespDTO result = new UserRespDTO();
        BeanUtil.copyProperties(userDO, result);
        result.setAvatar(avatarService.publicUrl(userDO.getAvatar()));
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

    @QueryCached(name = "UserServiceImpl.getUserInfo",
            keyPrefix = RedisKeyConstant.USER_PUBLIC_PROFILE_KEY,
            seconds = QueryCacheTtl.HOURS_6,
            access = NoQueryAccess.class,
            tables = {"t_user", "t_user_privacy"})
    public UserInfoRespDTO getUserInfo(Long userId) {
        UserDO userDO = accountSupport.queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        UserPrivacyDO privacy = userPrivacyMapper.selectOne(Wrappers.lambdaQuery(UserPrivacyDO.class)
                .eq(UserPrivacyDO::getUserId, userId));

        UserInfoRespDTO result = new UserInfoRespDTO();
        BeanUtil.copyProperties(userDO, result);
        result.setAvatar(avatarService.publicUrl(userDO.getAvatar()));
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
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Boolean updateProfile(Long userId, UserUpdateReqDTO requestParam) {
        securityGuards.ensure(userId);
        securityGuards.lock(userId);
        UserDO currentUser = accountSupport.queryActiveUserFromUserId(userId);
        if (currentUser == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }

        String oldEmail = aesUtil.decrypt(currentUser.getEmail());
        String oldEmailHash = currentUser.getEmailHash();
        String oldPhone = aesUtil.decrypt(currentUser.getPhone());
        String newEmail = requestParam.getEmail();
        String newPhone = requestParam.getPhone();
        boolean emailChanged = !newEmail.equals(oldEmail);
        boolean phoneChanged = !newPhone.equals(oldPhone);

        emailQuota.lock(oldEmailHash, aesUtil.hashForLookup(newEmail));
        securityGuards.lockUser(userId);

        if (emailChanged) {
            long emailBindCount = accountSupport.getEmailBindCount(newEmail);
            if (emailBindCount >= MAX_EMAIL_BIND_COUNT) {
                throw new ClientException(UserErrorCodeEnum.EMAIL_BIND_COUNT_EXCEED);
            }
        }
        LambdaUpdateWrapper<UserDO> updateWrapper = Wrappers.lambdaUpdate(UserDO.class)
                .eq(UserDO::getUserId, userId);

        if (StrUtil.isNotBlank(requestParam.getNickname())) {
            updateWrapper.set(UserDO::getNickname, requestParam.getNickname());
        } else if (requestParam.getNickname() != null) {
            updateWrapper.set(UserDO::getNickname, null);
        }

        if (emailChanged) {
            String encryptedEmail = aesUtil.encrypt(newEmail);
            String newEmailHash = aesUtil.hashForLookup(newEmail);
            updateWrapper.set(UserDO::getEmail, encryptedEmail);
            updateWrapper.set(UserDO::getEmailHash, newEmailHash);
        }

        if (phoneChanged) {
            String encryptedPhone = aesUtil.encrypt(newPhone);
            String newPhoneHash = aesUtil.hashForLookup(newPhone);
            updateWrapper.set(UserDO::getPhone, encryptedPhone);
            updateWrapper.set(UserDO::getPhoneHash, newPhoneHash);
        }

        if (StrUtil.isNotBlank(requestParam.getBio())) {
            updateWrapper.set(UserDO::getBio, requestParam.getBio());
        } else if (requestParam.getBio() != null) {
            updateWrapper.set(UserDO::getBio, null);
        }
        if (StrUtil.isNotBlank(requestParam.getRegion())) {
            updateWrapper.set(UserDO::getRegion, requestParam.getRegion());
        } else if (requestParam.getRegion() != null) {
            updateWrapper.set(UserDO::getRegion, null);
        }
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

        stringRedisTemplate.delete(RedisKeyConstant.USER_PROFILE_KEY + userId);
        stringRedisTemplate.delete(RedisKeyConstant.USER_PUBLIC_PROFILE_KEY + userId);

        if (emailChanged) {
            String newEmailHash = aesUtil.hashForLookup(newEmail);
            stringRedisTemplate.opsForSet().remove(
                    RedisKeyConstant.USER_EMAIL_COUNT_KEY + oldEmailHash, userId.toString());
            stringRedisTemplate.opsForSet().add(
                    RedisKeyConstant.USER_EMAIL_COUNT_KEY + newEmailHash, userId.toString());
        }
        if (phoneChanged) {
            String newPhoneHash = aesUtil.hashForLookup(newPhone);
            String oldPhoneHash = aesUtil.hashForLookup(oldPhone);
            stringRedisTemplate.opsForSet().remove(
                    RedisKeyConstant.USER_PHONE_KEY + oldPhoneHash, userId.toString());
            stringRedisTemplate.opsForSet().add(
                    RedisKeyConstant.USER_PHONE_KEY + newPhoneHash, userId.toString());
        }

        return true;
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
        stringRedisTemplate.delete(RedisKeyConstant.USER_PROFILE_KEY + userId);
        stringRedisTemplate.delete(RedisKeyConstant.USER_PUBLIC_PROFILE_KEY + userId);
        return Boolean.TRUE;
    }
}
