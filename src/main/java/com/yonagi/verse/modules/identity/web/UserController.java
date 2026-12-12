package com.yonagi.verse.modules.identity.web;

import com.yonagi.verse.modules.identity.web.dto.ConfirmCloseAccountReqDTO;
import com.yonagi.verse.modules.identity.web.dto.LoginDeviceRespDTO;
import com.yonagi.verse.modules.identity.web.dto.LoginHistoryRespDTO;
import com.yonagi.verse.modules.identity.web.dto.PrepareCloseAccountRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserInfoRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserLoginReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserLoginRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserPrivacyUpdateReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserRegisterReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserRegisterRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserResetPasswordReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserRespDTO;
import com.yonagi.verse.modules.identity.web.dto.UserSendingPhoneCodeReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserUpdatePasswordReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserUpdateReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserVerifyPhoneCodeReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserVerifyPhoneCodeRespDTO;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.modules.identity.service.LoginDeviceService;
import com.yonagi.verse.modules.identity.service.LoginHistoryService;
import com.yonagi.verse.modules.identity.service.UserAccountClosureService;
import com.yonagi.verse.modules.identity.service.UserAuthService;
import com.yonagi.verse.modules.identity.service.UserPasswordService;
import com.yonagi.verse.modules.identity.service.UserProfileService;
import com.yonagi.verse.modules.identity.service.UserRegistrationService;
import com.yonagi.verse.common.web.ClientRequestContexts;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/05/18 19:44
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/users")
public class UserController {

    private final UserRegistrationService userRegistrationService;
    private final UserAuthService userAuthService;
    private final UserProfileService userProfileService;
    private final UserPasswordService userPasswordService;
    private final UserAccountClosureService userAccountClosureService;
    private final LoginDeviceService loginDeviceService;
    private final LoginHistoryService loginHistoryService;

    @GetMapping("/hasUsername")
    public Result<Boolean> hasUsername(@RequestParam String username) {
        return Results.success(userRegistrationService.hasUsername(username));
    }

    @PostMapping("/register")
    public Result<UserRegisterRespDTO> register(@Valid @RequestBody UserRegisterReqDTO requestParam) {
        UserRegisterRespDTO dto = userRegistrationService.register(requestParam);
        return Results.success(dto);
    }

    @PostMapping("/login")
    public Result<UserLoginRespDTO> login(@Valid @RequestBody UserLoginReqDTO requestParam,
                                          HttpServletRequest request) {
        UserLoginRespDTO dto = userAuthService.login(requestParam, ClientRequestContexts.from(request));
        return Results.success(dto);
    }

    @GetMapping("/me")
    public Result<UserRespDTO> getCurrentUser(@CurrentUser Long userId,
                                              @RequestParam(defaultValue = "true") boolean mask) {
        UserRespDTO dto = userProfileService.getCurrentUser(userId, mask);
        return Results.success(dto);
    }

    @GetMapping("/getUserInfo")
    public Result<UserInfoRespDTO> getUserInfo(@RequestParam Long userId) {
        return Results.success(userProfileService.getUserInfo(userId));
    }

    @PostMapping("/me")
    public Result<Boolean> updateProfile(@CurrentUser Long userId,
                                         @Valid @RequestBody UserUpdateReqDTO requestParam) {
        return Results.success(userProfileService.updateProfile(userId, requestParam));
    }

    @GetMapping("/logout")
    public Result<Boolean> logout(@CurrentUser Long userId) {
        return Results.success(userAuthService.logout(userId));
    }

    @PostMapping("/updatePassword")
    public Result<Boolean> updatePassword(@CurrentUser Long userId,
                                          @Valid @RequestBody UserUpdatePasswordReqDTO requestParam) {
        return Results.success(userPasswordService.updatePassword(userId, requestParam));
    }

    @PostMapping("/password/reset/sendCode")
    public Result<Boolean> sendingPhoneCode(@Valid @RequestBody UserSendingPhoneCodeReqDTO requestParam) {
        return Results.success(userPasswordService.sendingPhoneCode(requestParam));
    }

    @PostMapping("/password/reset/verifyCode")
    public Result<UserVerifyPhoneCodeRespDTO> verifyCode(@Valid @RequestBody UserVerifyPhoneCodeReqDTO requestParam) {
        return Results.success(userPasswordService.verifyCode(requestParam));
    }

    @PostMapping("/password/reset")
    public Result<Boolean> resetPassword(@Valid @RequestBody UserResetPasswordReqDTO requestParam) {
        return Results.success(userPasswordService.resetPassword(requestParam));
    }

    @GetMapping("/account/cancel/prepare")
    public Result<PrepareCloseAccountRespDTO> prepareCloseAccount(@CurrentUser Long userId) {
        return Results.success(userAccountClosureService.prepareCloseAccount(userId));
    }

    @PostMapping("/account/cancel/sendCode")
    public Result<Boolean> closeAccountSendCode(@CurrentUser Long userId) {
        return Results.success(userAccountClosureService.closeAccountSendCode(userId));
    }

    @PostMapping("/account/cancel/confirm")
    public Result<Boolean> confirmCloseAccount(@CurrentUser Long userId,
                                               @Valid @RequestBody ConfirmCloseAccountReqDTO requestParam) {
        return Results.success(userAccountClosureService.confirmCloseAccount(userId, requestParam));
    }

    @GetMapping("/me/devices")
    public Result<List<LoginDeviceRespDTO>> listDevices(@CurrentUser Long userId) {
        return Results.success(loginDeviceService.listDevices(userId));
    }

    @DeleteMapping("/me/devices/{deviceId}")
    public Result<Boolean> kickDevice(@CurrentUser Long userId,
                                      @PathVariable String deviceId) {
        return Results.success(loginDeviceService.kickDevice(userId, deviceId));
    }

    @GetMapping("/me/login-history")
    public Result<LoginHistoryRespDTO> getLoginHistoryList(@CurrentUser Long userId,
                                                         @RequestParam @Valid Integer pageNum,
                                                         @RequestParam Integer pageSize) {
        PaginationPolicy.validate(pageNum, pageSize);
        return Results.success(loginHistoryService.getLoginHistoryList(userId, pageNum, pageSize));
    }

    @PostMapping(value = "/me/avatar", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<String> uploadAvatar(@CurrentUser Long userId,
                                       @RequestPart("file") MultipartFile file) {
        return Results.success(userProfileService.uploadAvatar(userId, file));
    }

    @PostMapping("/me/privacy")
    public Result<Boolean> updatePrivacy(@CurrentUser Long userId,
                                         @RequestBody @Valid UserPrivacyUpdateReqDTO requestParam) {
        return Results.success(userProfileService.updatePrivacy(userId, requestParam));
    }
}
