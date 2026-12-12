package com.yonagi.verse.modules.identity.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.web.dto.UserRegisterReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserRegisterRespDTO;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class UserRegistrationServiceTest {

    @Test
    void registerDelegatesToWriterUnderLockAndReleasesWhenHeld() throws Exception {
        UserMapper userMapper = mock(UserMapper.class);
        AesUtil aesUtil = mock(AesUtil.class);
        @SuppressWarnings("unchecked")
        RBloomFilter<String> bloom = mock(RBloomFilter.class);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        UserAccountSupport support = mock(UserAccountSupport.class);
        UserRegistrationWriter writer = mock(UserRegistrationWriter.class);

        when(bloom.contains("alice")).thenReturn(false);
        when(support.getEmailBindCount("alice@example.com")).thenReturn(0L);
        when(support.hasPhone("13800138000")).thenReturn(false);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(3L, 30L, TimeUnit.SECONDS)).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(aesUtil.hashForLookup("13800138000")).thenReturn("p-hash");
        when(aesUtil.hashForLookup("alice@example.com")).thenReturn("e-hash");

        UserDO saved = new UserDO();
        saved.setUserId(1001L);
        saved.setUsername("alice");
        saved.setNickname("Alice");
        when(writer.realRegister(any(), anyString(), anyString())).thenReturn(saved);

        UserRegistrationService service = new UserRegistrationService(
                userMapper, aesUtil, bloom, redisson, support, writer);
        UserRegisterReqDTO req = new UserRegisterReqDTO();
        req.setUsername("alice");
        req.setEmail("alice@example.com");
        req.setPhone("13800138000");

        UserRegisterRespDTO resp = service.register(req);

        assertEquals("alice", resp.getUsername());
        verify(writer).realRegister(req, "p-hash", "e-hash");
        verify(lock).unlock();
    }

    @Test
    void registerRejectsWhenLockContendedWithoutInvokingWriter() throws Exception {
        @SuppressWarnings("unchecked")
        RBloomFilter<String> bloom = mock(RBloomFilter.class);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        UserAccountSupport support = mock(UserAccountSupport.class);
        UserRegistrationWriter writer = mock(UserRegistrationWriter.class);

        when(bloom.contains("alice")).thenReturn(false);
        when(support.getEmailBindCount("alice@example.com")).thenReturn(0L);
        when(support.hasPhone("13800138000")).thenReturn(false);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any())).thenReturn(false);

        UserRegistrationService service = new UserRegistrationService(
                mock(UserMapper.class), mock(AesUtil.class), bloom, redisson, support, writer);
        UserRegisterReqDTO req = new UserRegisterReqDTO();
        req.setUsername("alice");
        req.setEmail("alice@example.com");
        req.setPhone("13800138000");

        ClientException ex = assertThrows(ClientException.class, () -> service.register(req));
        assertEquals(UserErrorCodeEnum.USERNAME_EXIST.code(), ex.getErrorCode());
        verifyNoInteractions(writer);
        verify(lock, never()).unlock();
    }
}
