package com.yonagi.verse.common.web;

import org.springframework.http.HttpStatus;

import java.util.Objects;

/**
 * 业务域错误码到 OpenAPI HTTP 响应语义的解析结果。
 *
 * @param status          映射后的真实 HTTP 状态码
 * @param overrideCode    可选覆盖响应体 {@code Result.code}（例如防租户枚举时统一对外输出同一错误码）
 * @param overrideMessage 可选覆盖响应体 {@code Result.message}（用于脱敏或防枚举统一文案）
 */
public record OpenApiErrorResolution(
        HttpStatus status,
        String overrideCode,
        String overrideMessage) {

    public OpenApiErrorResolution {
        Objects.requireNonNull(status, "status must not be null");
    }

    /** 仅指定 HTTP 状态码，沿用原始错误码与文案。 */
    public static OpenApiErrorResolution of(HttpStatus status) {
        return new OpenApiErrorResolution(status, null, null);
    }

    /** 指定 HTTP 状态码及脱敏/防枚举后的统一错误码与文案。 */
    public static OpenApiErrorResolution of(HttpStatus status, String overrideCode, String overrideMessage) {
        return new OpenApiErrorResolution(status, overrideCode, overrideMessage);
    }
}
