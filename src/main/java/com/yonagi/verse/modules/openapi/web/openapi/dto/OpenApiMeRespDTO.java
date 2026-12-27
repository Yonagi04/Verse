package com.yonagi.verse.modules.openapi.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * OpenAPI 当前主体脱敏资料与密钥自检响应 DTO（{@code GET /openapi/v1/users/me}）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiMeRespDTO {

    /** 当前认证用户的脱敏基础资料（不含原始手机/邮箱）。 */
    private UserView user;

    /** 当前调用所用 OpenAPI 密钥的实时权限与元数据快照（不含哈希与明文）。 */
    private ApiKeyView apiKey;

    /** 脱敏用户基础资料视图。 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UserView {

        /** 用户业务 ID（字符串防精度丢失）。 */
        private String userId;

        /** 登录用户名。 */
        private String username;

        /** 用户昵称。 */
        private String nickname;

        /** 脱敏邮箱。 */
        private String maskedEmail;

        /** 脱敏手机号。 */
        private String maskedPhone;

        /** 公开头像 URL。 */
        private String avatar;

        /** 个人简介。 */
        private String bio;

        /** 所在地区。 */
        private String region;

        /** 个人时区。 */
        private String timezone;
    }

    /** 当前 OpenAPI 密钥自检视图。 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ApiKeyView {

        /** OpenAPI Key 业务 ID（字符串）。 */
        private String openApiKeyId;

        /** 密钥名称。 */
        private String name;

        /** 脱敏展示掩码（如 vok_a1b2c3...9f0e）。 */
        private String maskedKey;

        /** 有效期策略编码。 */
        private String expiryPolicy;

        /** 实时状态（ACTIVE）。 */
        private String status;

        /** 过期时间（上海时区秒级 ISO-8601；长期有效为 null）。 */
        private String expiresAt;

        /** 创建时间（上海时区秒级 ISO-8601）。 */
        private String createdAt;

        /** 授予的标准 Scope 列表（历史全权密钥为 null）。 */
        private List<String> scopes;

        /** 允许访问的租户 ID 白名单（不限租户为 null）。 */
        private List<String> allowedTenantIds;

        /** 是否为历史全权密钥。 */
        private Boolean legacyFullAccess;
    }
}
