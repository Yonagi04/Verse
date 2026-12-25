package com.yonagi.verse.modules.openapi.api;

import com.yonagi.verse.common.convention.errorcode.IErrorCode;

/**
 * OpenAPI 密钥生命周期管理错误码（占用独立号段 A002310~A002399 / B002310~B002399）。
 */
public enum OpenApiErrorCodeEnum implements IErrorCode {

    /** 单用户活跃 OpenAPI 密钥数量达到上限。 */
    OPENAPI_KEY_LIMIT_EXCEEDED("A002310", "活跃 OpenAPI 密钥数量已达上限"),

    /** 密钥不存在或不属于当前用户。 */
    OPENAPI_KEY_NOT_FOUND("A002311", "OpenAPI 密钥不存在"),

    /** 密钥已被吊销，不可编辑或重复吊销。 */
    OPENAPI_KEY_ALREADY_REVOKED("A002312", "OpenAPI 密钥已吊销"),

    /** 密钥已自然过期，不可编辑名称。 */
    OPENAPI_KEY_EXPIRED_CANNOT_UPDATE("A002313", "已过期的 OpenAPI 密钥不可编辑"),

    /** 传入的有效期策略不在允许枚举集合内。 */
    OPENAPI_KEY_EXPIRY_POLICY_INVALID("A002314", "不支持的密钥有效期策略"),

    /** 密钥状态筛选参数不在允许枚举集合内。 */
    OPENAPI_KEY_STATUS_FILTER_INVALID("A002315", "不支持的密钥状态筛选条件"),

    /** 持久化写入 OpenAPI 密钥失败。 */
    OPENAPI_KEY_CREATE_FAILED("B002310", "OpenAPI 密钥创建失败"),

    /** 持久化更新 OpenAPI 密钥失败。 */
    OPENAPI_KEY_UPDATE_FAILED("B002311", "OpenAPI 密钥更新失败");

    private final String code;
    private final String message;

    OpenApiErrorCodeEnum(String code, String message) {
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
