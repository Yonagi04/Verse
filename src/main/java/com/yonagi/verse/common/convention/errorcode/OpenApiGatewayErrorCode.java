package com.yonagi.verse.common.convention.errorcode;

/**
 * OpenAPI 开放平台网关级通用错误码（位于 common 底座，不依赖任何业务模块）。
 */
public enum OpenApiGatewayErrorCode implements IErrorCode {

    /** 请求未携带 OpenAPI 密钥。 */
    OPENAPI_KEY_MISSING("A002300", "缺少 OpenAPI 密钥"),

    /** OpenAPI 密钥格式非法、不存在、已吊销或归属账号已停用。 */
    OPENAPI_KEY_INVALID("A002301", "OpenAPI 密钥无效或已吊销"),

    /** OpenAPI 密钥已过有效期。 */
    OPENAPI_KEY_EXPIRED("A002302", "OpenAPI 密钥已过期"),

    /** OpenAPI 密钥触发接口限流。 */
    OPENAPI_RATE_LIMITED("A002303", "请求过于频繁，请稍后重试"),

    /** 请求的开放平台接口路径不存在。 */
    OPENAPI_ENDPOINT_NOT_FOUND("A002304", "请求的开放平台接口不存在"),

    /** 请求的开放平台接口不支持当前 HTTP 方法。 */
    OPENAPI_METHOD_NOT_ALLOWED("A002305", "请求方法不支持"),

    /** 请求内容媒体类型不被支持。 */
    OPENAPI_MEDIA_TYPE_NOT_SUPPORTED("A002306", "请求内容类型不支持"),

    /** 请求 Accept 响应媒体类型不可接受。 */
    OPENAPI_MEDIA_TYPE_NOT_ACCEPTABLE("A002307", "响应媒体类型不可接受"),

    /** 当前 OpenAPI 密钥缺少访问目标接口所需的权限 Scope。 */
    OPENAPI_SCOPE_INSUFFICIENT("A002308", "当前 OpenAPI 密钥缺少访问该接口所需的权限 Scope"),

    /** 当前 OpenAPI 密钥的租户白名单不允许访问目标租户或跨租户个人资源。 */
    OPENAPI_TENANT_NOT_ALLOWED("A002309", "当前 OpenAPI 密钥的租户白名单不允许访问此资源"),

    /** 鉴权或限流基础设施暂不可用。 */
    OPENAPI_AUTH_UNAVAILABLE("B002300", "开放平台鉴权服务暂不可用，请稍后重试"),

    /** 开放平台全局开关已关闭。 */
    OPENAPI_DISABLED("B002301", "开放平台暂未开放");

    private final String code;
    private final String message;

    OpenApiGatewayErrorCode(String code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public String code() {
        return code;
    }

    @Override
    public String message() {
        return message;
    }
}
