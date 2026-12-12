package com.yonagi.verse.modules.identity.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.JwtUtil;
import com.yonagi.verse.common.security.UserSecurityLocks;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserSecurityGuardMapper;
import com.yonagi.verse.modules.identity.web.dto.UserResetPasswordReqDTO;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class UserPasswordServiceTest {

    @Test
    void resetPasswordAcquiresUserLockAndDelegatesToTransactionalExecutor() {
        UserMapper userMapper = mock(UserMapper.class);
        AesUtil aesUtil = mock(AesUtil.class);
        UserSecurityLocks locks = mock(UserSecurityLocks.class);
        UserPasswordResetExecutor executor = mock(UserPasswordResetExecutor.class);

        when(aesUtil.hashForLookup("13800138000")).thenReturn("p-hash");
        UserDO user = new UserDO();
        user.setUserId(99L);
        when(userMapper.selectOne(any())).thenReturn(user);
        when(locks.withUser(eq(99L), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Supplier<Boolean> supplier = inv.getArgument(1);
            return supplier.get();
        });
        when(executor.resetPasswordCore(eq(99L), eq("p-hash"), anyString(), eq("NewPass123!")))
                .thenReturn(true);

        UserPasswordService service = new UserPasswordService(
                userMapper,
                mock(PasswordEncoder.class),
                aesUtil,
                mock(JwtUtil.class),
                mock(UserSecurityGuardMapper.class),
                locks,
                mock(VerificationSmsService.class),
                mock(VerificationCodeStore.class),
                mock(UserAccountSupport.class),
                executor);

        UserResetPasswordReqDTO req = new UserResetPasswordReqDTO();
        req.setPhone("13800138000");
        req.setToken("reset-token");
        req.setPassword("NewPass123!");

        assertTrue(service.resetPassword(req));
        verify(locks).withUser(eq(99L), any());
        verify(executor).resetPasswordCore(eq(99L), eq("p-hash"), anyString(), eq("NewPass123!"));
    }

    @Test
    void resetPasswordRejectsUnknownPhoneWithoutLockingOrExecuting() {
        UserMapper userMapper = mock(UserMapper.class);
        AesUtil aesUtil = mock(AesUtil.class);
        UserSecurityLocks locks = mock(UserSecurityLocks.class);
        UserPasswordResetExecutor executor = mock(UserPasswordResetExecutor.class);

        when(aesUtil.hashForLookup("13900139000")).thenReturn("missing");
        when(userMapper.selectOne(any())).thenReturn(null);

        UserPasswordService service = new UserPasswordService(
                userMapper,
                mock(PasswordEncoder.class),
                aesUtil,
                mock(JwtUtil.class),
                mock(UserSecurityGuardMapper.class),
                locks,
                mock(VerificationSmsService.class),
                mock(VerificationCodeStore.class),
                mock(UserAccountSupport.class),
                executor);

        UserResetPasswordReqDTO req = new UserResetPasswordReqDTO();
        req.setPhone("13900139000");
        req.setToken("reset-token");
        req.setPassword("NewPass123!");

        ClientException ex = assertThrows(ClientException.class, () -> service.resetPassword(req));
        assertEquals(UserErrorCodeEnum.USER_NOT_EXIST.code(), ex.getErrorCode());
        verifyNoInteractions(locks, executor);
    }
}
