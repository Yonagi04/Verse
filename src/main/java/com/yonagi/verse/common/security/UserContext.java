package com.yonagi.verse.common.security;

import lombok.Data;
import lombok.experimental.Accessors;

import java.util.List;
import java.util.Set;

/**
 * 用户上下文 — 存储当前请求的用户信息及权限
 *
 * @author Yonagi
 */
@Data
@Accessors(chain = true)
public class UserContext {

    /**
     * 用户业务 ID
     */
    private Long userId;

    /**
     * 用户名
     */
    private String username;
    /** 当前JWT反向索引指纹，用于安全写入时再次检查会话 */
    private String tokenHash;

    /**
     * 当前活跃租户 ID
     */
    private Long currentTenantId;

    /**
     * 用户在当前活跃租户下的角色（SUPER_ADMIN / ADMIN / MEMBER）
     */
    private String role;

    /**
     * 用户在当前活跃租户下的权限 code 列表，对应 {@link com.yonagi.verse.common.enums.PermissionEnum#getCode()}
     */
    private List<String> authorities;

    /**
     * API Key 业务 ID（API Key 认证场景写入，JWT 场景为 null）
     */
    private Long apiKeyId;

    /**
     * API Key 级 RPM 上限（NULL=不限，仅 API Key 认证场景写入）
     */
    private Integer apiKeyRateLimitRpm;

    /**
     * API Key 级 TPM 上限（NULL=不限，仅 API Key 认证场景写入）
     */
    private Integer apiKeyRateLimitTpm;

    /**
     * 当前请求的认证凭证类型（JWT / API_KEY / OPENAPI_KEY）
     */
    private AuthTypeEnum authType;

    /**
     * OpenAPI Key 业务 ID（仅 OpenAPI Key 认证场景写入，其他场景为 null）
     */
    private Long openApiKeyId;

    /**
     * 是否为存量全权 OpenAPI 密钥（仅 {@code scopes_json IS NULL} 的历史密钥为 true）
     */
    private boolean openApiLegacyFullAccess;

    /**
     * OpenAPI 密钥授予的 Scope 编码不可变集合（历史全权或非 OpenAPI 场景为 null）
     */
    private Set<String> openApiScopes;

    /**
     * OpenAPI 密钥限定的允许租户 ID 不可变白名单（不限租户或非 OpenAPI 场景为 null）
     */
    private Set<Long> openApiAllowedTenantIds;
}
