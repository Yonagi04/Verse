package com.yonagi.verse.modules.identity.web;

import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.GlobalExceptionHandler;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.service.LoginDeviceService;
import com.yonagi.verse.modules.identity.service.LoginHistoryService;
import com.yonagi.verse.modules.identity.service.UserAccountClosureService;
import com.yonagi.verse.modules.identity.service.UserAuthService;
import com.yonagi.verse.modules.identity.service.UserPasswordService;
import com.yonagi.verse.modules.identity.service.UserProfileService;
import com.yonagi.verse.modules.identity.service.UserRegistrationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证 {@code POST /api/v1/users/me/avatar} 的 multipart 分片绑定与客户端错误契约。
 */
class UserAvatarControllerTest {

    private final UserProfileService userProfileService = mock(UserProfileService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        UserController controller = new UserController(
                mock(UserRegistrationService.class),
                mock(UserAuthService.class),
                userProfileService,
                mock(UserPasswordService.class),
                mock(UserAccountClosureService.class),
                mock(LoginDeviceService.class),
                mock(LoginHistoryService.class));
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        UserContextHolder.set(new UserContext().setUserId(42L).setUsername("alice"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void bindsMultipartFilePartAndReturnsAvatarUrl() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "avatar.png", "image/png", new byte[] {1, 2, 3, 4});
        when(userProfileService.uploadAvatar(eq(42L), any())).thenReturn("https://cdn.example.test/verse/avatars/42/a.webp");

        mvc.perform(multipart("/api/v1/users/me/avatar").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data").value("https://cdn.example.test/verse/avatars/42/a.webp"));

        verify(userProfileService).uploadAvatar(eq(42L), any());
    }

    @Test
    void rejectsMissingFilePartAsClientError() throws Exception {
        mvc.perform(multipart("/api/v1/users/me/avatar"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(BaseErrorCode.CLIENT_ERROR.code()));

        verifyNoInteractions(userProfileService);
    }

    @Test
    void rejectsNonMultipartContentTypeAsClientError() throws Exception {
        mvc.perform(post("/api/v1/users/me/avatar")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"file\":\"invalid\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(BaseErrorCode.CLIENT_ERROR.code()));

        verifyNoInteractions(userProfileService);
    }

    @Test
    void propagatesAvatarValidationFailureCode() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "bad.gif", "image/gif", new byte[] {1, 2, 3});
        when(userProfileService.uploadAvatar(eq(42L), any()))
                .thenThrow(new ClientException(UserErrorCodeEnum.AVATAR_TYPE_INVALID));

        mvc.perform(multipart("/api/v1/users/me/avatar").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(UserErrorCodeEnum.AVATAR_TYPE_INVALID.code()));
    }
}
