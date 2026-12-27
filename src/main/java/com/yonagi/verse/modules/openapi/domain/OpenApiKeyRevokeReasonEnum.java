package com.yonagi.verse.modules.openapi.domain;

/**
 * OpenAPI 密钥吊销原因枚举。
 */
public enum OpenApiKeyRevokeReasonEnum {

    /** 用户在个人中心主动吊销。 */
    USER_REVOKED,

    /** 归属用户注销账号触发级联吊销。 */
    USER_CLOSED,

    /** 安全管理员应急吊销。 */
    SECURITY_ADMIN
}
