package com.yonagi.verse.modules.identity.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.async.api.DomainEventPublisher;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserSecuritySerialized;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.util.DeviceUtil;
import com.yonagi.verse.common.util.GeoIpUtil;
import com.yonagi.verse.common.web.ClientRequestContext;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.api.UserStatusEnum;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.web.dto.UserLoginReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserLoginRespDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.List;

/**
 * 用户密码登录与会话登出服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserAuthService {

    private static final String CLOSED_ACCOUNT_LOGIN_WARNING = "您的账号已于%s申请并完成了注销，感谢您使用 Verse，祝您生活愉快！";
    private static final DateTimeFormatter CANCEL_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy年MM月dd日");
    private static final List<String> LOGIN_RESULTS = List.of("成功", "失败");
    private static final List<String> LOGIN_FAIL_REASON = List.of("密码错误", "被封禁用户尝试登录", "已注销用户尝试登录");

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final AesUtil aesUtil;
    private final GeoIpUtil geoIpUtil;
    private final DomainEventPublisher domainEventPublisher;
    private final UserLoginSessionService loginSessions;
    private final LoginDeviceService loginDeviceService;

    public UserLoginRespDTO login(UserLoginReqDTO requestParam, ClientRequestContext clientContext) {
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
        if (userDO.getStatus() == null
                || userDO.getStatus().equals(UserStatusEnum.USER_STATUS_DISABLED.getStatusCode())) {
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

    @UserSecuritySerialized
    public Boolean logout(Long userId) {
        loginSessions.revokeCurrent(userId).ifPresent(deviceId -> loginDeviceService.logoutDevice(userId, deviceId));
        return true;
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
