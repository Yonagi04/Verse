package com.yonagi.verse.modules.openapi.web.openapi;

import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.AuthTypeEnum;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.OpenApiExceptionHandler;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import com.yonagi.verse.common.web.OpenApiRequestIds;
import com.yonagi.verse.common.web.OpenApiResponseAdvice;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.api.UserMaskedProfilePort;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyGenerator;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyStatusEnum;
import com.yonagi.verse.modules.openapi.infra.entity.OpenApiKeyDO;
import com.yonagi.verse.modules.openapi.infra.mapper.OpenApiKeyMapper;
import com.yonagi.verse.modules.openapi.service.OpenApiMeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OpenApiMeControllerMockMvcTest {

    private UserMaskedProfilePort maskedProfilePort;
    private OpenApiKeyMapper openApiKeyMapper;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        maskedProfilePort = mock(UserMaskedProfilePort.class);
        openApiKeyMapper = mock(OpenApiKeyMapper.class);
        OpenApiMeService meService = new OpenApiMeService(
                maskedProfilePort, openApiKeyMapper, new OpenApiKeyGenerator());
        OpenApiHttpStatusMapper statusMapper = new OpenApiHttpStatusMapper(
                List.of(new OpenApiIdentityErrorStatusContributor()));

        mvc = MockMvcBuilders.standaloneSetup(new OpenApiMeController(meService))
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver())
                .setControllerAdvice(new OpenApiExceptionHandler(statusMapper), new OpenApiResponseAdvice())
                .build();

        UserContextHolder.set(new UserContext()
                .setUserId(42L)
                .setUsername("alice")
                .setAuthType(AuthTypeEnum.OPENAPI_KEY)
                .setOpenApiKeyId(9001L));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void returnsMaskedProfileAndLiveKeyMetadataWithoutSecrets() throws Exception {
        OpenApiKeyDO key = activeKey();
        when(openApiKeyMapper.selectOwnedKey(9001L, 42L)).thenReturn(key);
        when(maskedProfilePort.getMaskedProfile(42L)).thenReturn(
                new UserMaskedProfilePort.MaskedUserProfileView(
                        42L, "alice", "Alice", "a***@example.com", "138****0000",
                        "https://cdn.example.com/a.png", "bio", "CN", "Asia/Shanghai"));

        mvc.perform(get("/openapi/v1/users/me"))
                .andExpect(status().isOk())
                .andExpect(header().exists(OpenApiRequestIds.HEADER_NAME))
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.user.userId").value("42"))
                .andExpect(jsonPath("$.data.user.maskedEmail").value("a***@example.com"))
                .andExpect(jsonPath("$.data.user.maskedPhone").value("138****0000"))
                .andExpect(jsonPath("$.data.apiKey.openApiKeyId").value("9001"))
                .andExpect(jsonPath("$.data.apiKey.maskedKey").value("vok_a1b2c3...9f0e"))
                .andExpect(jsonPath("$.data.apiKey.scopes[0]").value("identity:read"))
                .andExpect(jsonPath("$.data.apiKey.allowedTenantIds[0]").value("2001"))
                .andExpect(jsonPath("$.data.apiKey.legacyFullAccess").value(false))
                .andExpect(jsonPath("$.data.apiKey.keyHash").doesNotExist())
                .andExpect(jsonPath("$.data.apiKey.createdAt").value("2026-12-25T12:00:00+08:00"));
    }

    @Test
    void rejectsConcurrentlyRevokedExpiredKeyAndDeactivatedUserWith401() throws Exception {
        // Revoked key between filter and controller
        OpenApiKeyDO revoked = activeKey();
        revoked.setStatus(OpenApiKeyStatusEnum.STORED_REVOKED);
        when(openApiKeyMapper.selectOwnedKey(9001L, 42L)).thenReturn(revoked);

        mvc.perform(get("/openapi/v1/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code()));

        // Expired key
        OpenApiKeyDO expired = activeKey();
        expired.setExpiresAt(LocalDateTime.of(2020, 1, 1, 0, 0));
        when(openApiKeyMapper.selectOwnedKey(9001L, 42L)).thenReturn(expired);

        mvc.perform(get("/openapi/v1/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_KEY_EXPIRED.code()));

        // Concurrent user closure -> B000200 masked to 401 A002301
        when(openApiKeyMapper.selectOwnedKey(9001L, 42L)).thenReturn(activeKey());
        when(maskedProfilePort.getMaskedProfile(42L))
                .thenThrow(new ClientException(UserErrorCodeEnum.USER_NOT_EXIST));

        mvc.perform(get("/openapi/v1/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code()));

        // Missing key row -> 401 A002301
        when(openApiKeyMapper.selectOwnedKey(9001L, 42L)).thenReturn(null);
        mvc.perform(get("/openapi/v1/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code()));

        // Corrupt scopes JSON on active key -> fail-closed 401 A002301
        OpenApiKeyDO corrupt = activeKey();
        corrupt.setScopesJson("[]");
        when(openApiKeyMapper.selectOwnedKey(9001L, 42L)).thenReturn(corrupt);
        mvc.perform(get("/openapi/v1/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code()));

        // Missing openApiKeyId in context -> 401 A002301
        UserContextHolder.set(new UserContext()
                .setUserId(42L)
                .setUsername("alice")
                .setAuthType(AuthTypeEnum.OPENAPI_KEY));
        mvc.perform(get("/openapi/v1/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code()));

        // Never-expiring key (expiresAt == null) succeeds & unrelated error code falls through contributor
        UserContextHolder.set(new UserContext()
                .setUserId(42L)
                .setUsername("alice")
                .setAuthType(AuthTypeEnum.OPENAPI_KEY)
                .setOpenApiKeyId(9001L));
        OpenApiKeyDO neverExpire = activeKey();
        neverExpire.setExpiresAt(null);
        when(openApiKeyMapper.selectOwnedKey(9001L, 42L)).thenReturn(neverExpire);
        doReturn(new UserMaskedProfilePort.MaskedUserProfileView(
                null, "alice", "Alice", null, null, null, null, null, null))
                .when(maskedProfilePort).getMaskedProfile(42L);
        mvc.perform(get("/openapi/v1/users/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.apiKey.expiresAt").doesNotExist());
    }

    private OpenApiKeyDO activeKey() {
        OpenApiKeyDO key = new OpenApiKeyDO();
        key.setOpenApiKeyId(9001L);
        key.setUserId(42L);
        key.setName("Monitor Key");
        key.setKeyPrefix("vok_a1b2c3");
        key.setKeySuffix("9f0e");
        key.setExpiryPolicy("THREE_MONTHS");
        key.setStatus(OpenApiKeyStatusEnum.STORED_ACTIVE);
        key.setExpiresAt(LocalDateTime.of(2027, 6, 1, 0, 0));
        key.setScopesJson("[\"identity:read\",\"tenant:read\"]");
        key.setAllowedTenantIdsJson("[2001]");
        key.setCreateTime(LocalDateTime.of(2026, 12, 25, 12, 0));
        return key;
    }
}
