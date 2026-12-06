package com.yonagi.verse.modules.identity.service;

import cn.hutool.crypto.digest.DigestUtil;
import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.common.security.UserSecuritySerialized;
import com.yonagi.verse.modules.identity.infra.entity.LoginDeviceDO;
import com.yonagi.verse.modules.identity.infra.mapper.LoginDeviceMapper;
import com.yonagi.verse.modules.identity.web.dto.LoginDeviceRespDTO;
import com.yonagi.verse.modules.identity.web.dto.LoginSessionVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/09 15:05
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LoginDeviceService {

    private final LoginDeviceMapper loginDeviceMapper;
    private final StringRedisTemplate stringRedisTemplate;
    private final UserLoginSessionService sessions;

    public List<LoginDeviceRespDTO> listDevices(Long userId) {
        String hashKey = RedisKeyConstant.USER_DEVICES_KEY + userId;
        Map<Object, Object> onlineDevices = stringRedisTemplate.opsForHash().entries(hashKey);

        String currentDeviceId = sessions.currentDeviceId(userId).orElse(null);

        List<LoginDeviceDO> allDevices = loginDeviceMapper.selectList(Wrappers.lambdaQuery(LoginDeviceDO.class)
                .eq(LoginDeviceDO::getUserId, userId)
                .eq(LoginDeviceDO::getStatus, 1)
                .orderByDesc(LoginDeviceDO::getLastLoginAt));
        return allDevices.stream().map(device -> LoginDeviceRespDTO.builder()
                .deviceId(device.getDeviceId())
                .deviceName(device.getDeviceName())
                .region(device.getRegion())
                .ip(device.getIp())
                .lastLoginAt(device.getLastLoginAt())
                .online(onlineDevices.containsKey(device.getDeviceId()))
                .currentDevice(device.getDeviceId().equals(currentDeviceId))
                .build()).collect(Collectors.toList());
    }

    @UserSecuritySerialized
    public Boolean kickDevice(Long userId, String deviceId) {
        String currentDeviceId = sessions.currentDeviceId(userId).orElse(null);
        if (deviceId.equals(currentDeviceId)) {
            throw new ClientException(UserErrorCodeEnum.CANNOT_KICK_CURRENT_DEVICE);
        }

        String hashKey = RedisKeyConstant.USER_DEVICES_KEY + userId;
        Object sessionJson = stringRedisTemplate.opsForHash().get(hashKey, deviceId);
        if (sessionJson != null) {
            LoginSessionVO session = JSON.parseObject(sessionJson.toString(), LoginSessionVO.class);
            String tokenHash = DigestUtil.md5Hex(session.getToken());
            stringRedisTemplate.delete(RedisKeyConstant.USER_LOGIN_TOKEN_KEY + tokenHash);
        }
        stringRedisTemplate.opsForHash().delete(hashKey, deviceId);
        loginDeviceMapper.update(Wrappers.lambdaUpdate(LoginDeviceDO.class)
                .eq(LoginDeviceDO::getUserId, userId)
                .eq(LoginDeviceDO::getDeviceId, deviceId)
                .set(LoginDeviceDO::getStatus, 0));

        return Boolean.TRUE;
    }

    public void upsertLoginDevice(Long userId, String deviceId, String deviceName, String ip, String region) {
        LoginDeviceDO existing = loginDeviceMapper.selectOne(
                Wrappers.lambdaQuery(LoginDeviceDO.class)
                        .eq(LoginDeviceDO::getUserId, userId)
                        .eq(LoginDeviceDO::getDeviceId, deviceId));
        if (existing != null) {
            loginDeviceMapper.update(Wrappers.lambdaUpdate(LoginDeviceDO.class)
                            .eq(LoginDeviceDO::getId, existing.getId())
                            .set(LoginDeviceDO::getDeviceName, deviceName)
                            .set(LoginDeviceDO::getIp, ip)
                            .set(LoginDeviceDO::getRegion, region)
                            .set(LoginDeviceDO::getStatus, 1));
        } else {
            LoginDeviceDO device = LoginDeviceDO.builder()
                    .deviceId(deviceId)
                    .userId(userId)
                    .deviceName(deviceName)
                    .ip(ip)
                    .region(region)
                    .status(1)
                    .firstLoginAt(new Date())
                    .build();
            loginDeviceMapper.insert(device);
        }
    }

    public void logoutDevice(Long userId, String deviceId) {
        loginDeviceMapper.update(Wrappers.lambdaUpdate(LoginDeviceDO.class)
                .eq(LoginDeviceDO::getUserId, userId)
                .eq(LoginDeviceDO::getDeviceId, deviceId)
                .set(LoginDeviceDO::getStatus, 0));
    }

    public void logoutAllDevice(Long userId) {
        loginDeviceMapper.update(Wrappers.lambdaUpdate(LoginDeviceDO.class)
                .eq(LoginDeviceDO::getUserId, userId)
                .set(LoginDeviceDO::getStatus, 0));
    }
}
