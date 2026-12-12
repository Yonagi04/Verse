package com.yonagi.verse.modules.identity.service;

import cn.hutool.crypto.digest.DigestUtil;
import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserStatusEnum;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserSecurityGuardMapper;
import com.yonagi.verse.modules.identity.web.dto.LoginSessionVO;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 账号子域共享内部支持组件，封装活跃账号查询、手机号/邮箱绑定查询与全设备登出。
 */
@Component
@RequiredArgsConstructor
public class UserAccountSupport {

    private final UserMapper userMapper;
    private final AesUtil aesUtil;
    private final UserSecurityGuardMapper securityGuards;
    private final StringRedisTemplate stringRedisTemplate;
    private final LoginDeviceService loginDeviceService;

    public UserDO queryActiveUserFromUserId(Long userId) {
        LambdaQueryWrapper<UserDO> queryWrapper = Wrappers.lambdaQuery(UserDO.class)
                .eq(UserDO::getUserId, userId)
                .eq(UserDO::getDelFlag, 0)
                .eq(UserDO::getStatus, UserStatusEnum.USER_STATUS_ACTIVE.getStatusCode());
        return userMapper.selectOne(queryWrapper);
    }

    public boolean hasPhone(String phone) {
        String phoneHash = aesUtil.hashForLookup(phone);
        return userMapper.selectCount(Wrappers.lambdaQuery(UserDO.class).eq(UserDO::getPhoneHash, phoneHash)) > 0;
    }

    public long getEmailBindCount(String email) {
        String emailHash = aesUtil.hashForLookup(email);
        Long count = securityGuards.emailCount(emailHash);
        return count == null ? 0L : count;
    }

    public void logoutAllDevices(Long userId) {
        String hashKey = RedisKeyConstant.USER_DEVICES_KEY + userId;
        Map<Object, Object> sessions = stringRedisTemplate.opsForHash().entries(hashKey);
        for (Object sessionJson : sessions.values()) {
            LoginSessionVO session = JSON.parseObject(sessionJson.toString(), LoginSessionVO.class);
            if (session != null && session.getToken() != null) {
                String tokenHash = DigestUtil.md5Hex(session.getToken());
                stringRedisTemplate.delete(RedisKeyConstant.USER_LOGIN_TOKEN_KEY + tokenHash);
            }
        }
        stringRedisTemplate.delete(hashKey);
        loginDeviceService.logoutAllDevice(userId);
    }
}
