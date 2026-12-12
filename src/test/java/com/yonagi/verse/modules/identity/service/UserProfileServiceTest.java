package com.yonagi.verse.modules.identity.service;

import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserPrivacyMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserSecurityGuardMapper;
import com.yonagi.verse.modules.identity.web.dto.UserUpdateReqDTO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class UserProfileServiceTest {

    @Test
    void profileUpdateFailureDoesNotLogContactDetails(CapturedOutput output) {
        AesUtil aesUtil = mock(AesUtil.class);
        UserMapper userMapper = mock(UserMapper.class);
        UserSecurityGuardMapper securityGuards = mock(UserSecurityGuardMapper.class);
        EmailQuotaService emailQuota = mock(EmailQuotaService.class);
        UserAccountSupport accountSupport = new UserAccountSupport(
                userMapper, aesUtil, securityGuards, mock(StringRedisTemplate.class), mock(LoginDeviceService.class));
        UserProfileService profileService = new UserProfileService(
                userMapper,
                mock(UserPrivacyMapper.class),
                aesUtil,
                securityGuards,
                emailQuota,
                List.of(),
                mock(StringRedisTemplate.class),
                mock(AvatarService.class),
                accountSupport);

        long userId = 42L;
        String email = "private-profile-fixture@example.com";
        String phone = "13800000000";
        UserUpdateReqDTO request = new UserUpdateReqDTO();
        request.setEmail(email);
        request.setPhone(phone);
        UserDO user = new UserDO();
        user.setEmail("encrypted-email");
        user.setPhone("encrypted-phone");
        when(userMapper.selectOne(any())).thenReturn(user);
        when(aesUtil.decrypt(user.getEmail())).thenReturn(email);
        when(aesUtil.decrypt(user.getPhone())).thenReturn(phone);
        when(userMapper.update(isNull(), any())).thenReturn(-1);

        ServerException failure = assertThrows(ServerException.class,
                () -> profileService.updateProfile(userId, request));

        assertThat(failure.getErrorCode()).isEqualTo(UserErrorCodeEnum.USER_UPDATE_ERROR.code());
        assertThat(output.getAll()).contains("userId", Long.toString(userId)).doesNotContain(email, phone);
    }
}
