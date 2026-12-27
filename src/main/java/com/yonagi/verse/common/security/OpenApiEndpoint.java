package com.yonagi.verse.common.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记开放平台 OpenAPI 控制器（路径位于 {@code /openapi/**}）。
 *
 * <p>被标记的控制器自动纳入 {@code OpenApiExceptionHandler}（真实 HTTP 状态码映射）与
 * {@code OpenApiResponseAdvice}（自动回填 {@code Result.requestId}），与控制台 {@code /api/v1/**}
 * 契约彻底隔离。</p>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface OpenApiEndpoint {
}
