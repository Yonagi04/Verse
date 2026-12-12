package com.yonagi.verse.modules.identity.service;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.crypto.digest.DigestUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.JwtUtil;
import com.yonagi.verse.common.security.UserSecurityLocks;
import com.yonagi.verse.common.security.UserSecuritySerialized;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserSecurityGuardMapper;
import com.yonagi.verse.modules.identity.web.dto.UserResetPasswordReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserSendingPhoneCodeReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserUpdatePasswordReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserVerifyPhoneCodeReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserVerifyPhoneCodeRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 用户密码修改、短信重置发码、验证码核验与密码重置服务。
 */
@Service
@RequiredArgsConstructor
public class UserPasswordService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final AesUtil aesUtil;
    private final JwtUtil jwtUtil;
    private final UserSecurityGuardMapper securityGuards;
    private final UserSecurityLocks securityLocks;
    private final VerificationSmsService verificationSms;
    private final VerificationCodeStore verificationCodes;
    private final UserAccountSupport accountSupport;
    private final UserPasswordResetExecutor passwordResetExecutor;

    @UserSecuritySerialized
    @Transactional(rollbackFor = Exception.class)
    public Boolean updatePassword(Long userId, UserUpdatePasswordReqDTO requestParam) {
        securityGuards.ensure(userId);
        securityGuards.lock(userId);
        UserDO userDO = accountSupport.queryActiveUserFromUserId(userId);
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
        if (update > 0) {
            securityGuards.invalidate(userId);
        }
        return update > 0;
    }

    public Boolean sendingPhoneCode(UserSendingPhoneCodeReqDTO requestParam) {
        if (!accountSupport.hasPhone(requestParam.getPhone())) {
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
        return securityLocks.withUser(userDO.getUserId(), () -> passwordResetExecutor.resetPasswordCore(
                userDO.getUserId(), phoneHash, tokenHash, requestParam.getPassword()));
    }
}
