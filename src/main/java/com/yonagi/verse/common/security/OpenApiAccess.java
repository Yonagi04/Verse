package com.yonagi.verse.common.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明开放平台接口方法所需的权限 Scope 与租户白名单裁决模式。
 *
 * <p>每个位于 {@link OpenApiEndpoint} 控制器中的请求处理方法都必须标注本注解；
 * {@link OpenApiAuthorizationInterceptor} 采用 Fail-Closed 原则，未标注的 OpenAPI 端点将被拒绝。</p>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface OpenApiAccess {

    /** 访问该接口所需的标准权限 Scope。 */
    OpenApiScopeEnum scope();

    /** 该接口的租户白名单裁决模式。 */
    OpenApiTenantScopeMode tenantScope();

    /** 当 {@link #tenantScope()} 为 {@link OpenApiTenantScopeMode#PATH_TENANT} 时对应的路径变量名。 */
    String tenantPathVariable() default "tenantId";
}
