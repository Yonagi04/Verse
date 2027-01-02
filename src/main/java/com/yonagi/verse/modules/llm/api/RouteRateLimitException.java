package com.yonagi.verse.modules.llm.api;

import com.yonagi.verse.common.convention.errorcode.IErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;

/**
 * 智能路由动态退避限流异常（携带动态 {@code Retry-After} 秒数，供 OpenAI 兼容端点返回 HTTP 429 与 {@code rate_limit_error}）。
 */
public class RouteRateLimitException extends ClientException {

    private final long retryAfterSeconds;

    public RouteRateLimitException(String message, IErrorCode errorCode, long retryAfterSeconds) {
        super(message, errorCode);
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
    }

    /** 动态建议退避秒数（恒 {@code >= 1}）。 */
    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
