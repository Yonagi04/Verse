package com.yonagi.verse.modules.identity.api;

/**
 * 本人脱敏账号资料只读端口，供开放平台身份自检接口（{@code GET /openapi/v1/users/me}）复用，
 * 隔离跨模块对 {@code UserProfileService} 与 {@code UserRespDTO} 的直接依赖。
 */
public interface UserMaskedProfilePort {

    /**
     * 读取指定活跃用户的脱敏基础资料（强制脱敏手机号与邮箱，绝不返回明文 PII）。
     *
     * @param userId 用户业务 ID
     * @return 脱敏资料视图
     */
    MaskedUserProfileView getMaskedProfile(Long userId);

    /** 本人脱敏基础资料视图。 */
    record MaskedUserProfileView(
            /** 用户业务 ID。 */ Long userId,
            /** 登录用户名。 */ String username,
            /** 用户昵称。 */ String nickname,
            /** 脱敏邮箱。 */ String maskedEmail,
            /** 脱敏手机号。 */ String maskedPhone,
            /** 公开头像 URL。 */ String avatar,
            /** 个人简介。 */ String bio,
            /** 所在地区。 */ String region,
            /** 个人时区。 */ String timezone) {
    }
}
