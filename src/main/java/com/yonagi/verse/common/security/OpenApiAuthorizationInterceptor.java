package com.yonagi.verse.common.security;

import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.web.OpenApiRequestIds;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * OpenAPI 开放平台细粒度 Scope 与租户白名单授权拦截器。
 *
 * <p>挂载于 {@code /openapi} 与 {@code /openapi/**}：在 Spring MVC 完成路由与路径变量解析后、
 * 进入控制器方法前执行 Fail-Closed 授权判定；对越界租户在不触达业务库的情况下直接返回 403。</p>
 */
@Slf4j
@Component
public class OpenApiAuthorizationInterceptor implements HandlerInterceptor {

    private static final String METRIC_AUTHZ = "verse.openapi.authz.total";
    private static final Pattern POSITIVE_LONG_PATTERN = Pattern.compile("^[1-9][0-9]{0,18}$");

    private final MeterRegistry meterRegistry;

    @Autowired
    public OpenApiAuthorizationInterceptor(@Autowired(required = false) MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 非控制器处理器（如未匹配路由的 ResourceHttpRequestHandler）直接放行，保留标准 404/405 响应。
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return true;
        }

        String requestId = OpenApiRequestIds.current(request);
        String route = routePattern(request);
        UserContext context = UserContextHolder.get();
        if (context == null || context.getUserId() == null || context.getAuthType() != AuthTypeEnum.OPENAPI_KEY) {
            recordMetric("unauthenticated");
            log.warn("[openapi-authz] 缺少有效 OpenAPI 认证上下文: requestId={}, route={}", requestId, route);
            throw new ClientException(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID);
        }

        OpenApiAccess access = handlerMethod.getMethodAnnotation(OpenApiAccess.class);
        if (access == null) {
            recordMetric("misconfigured");
            log.error("[openapi-authz] 开放平台端点缺少 @OpenApiAccess 声明（Fail-Closed）: requestId={}, route={}, handler={}",
                    requestId, route, handlerMethod.getShortLogMessage());
            throw new ServerException(BaseErrorCode.SERVICE_ERROR);
        }

        String requiredScope = access.scope().code();
        if (!context.isOpenApiLegacyFullAccess()) {
            Set<String> grantedScopes = context.getOpenApiScopes();
            if (grantedScopes == null || !grantedScopes.contains(requiredScope)) {
                recordMetric("scope_denied");
                log.warn("[openapi-authz] 拒绝越权 Scope 调用: requestId={}, keyId={}, route={}, requiredScope={}",
                        requestId, context.getOpenApiKeyId(), route, requiredScope);
                throw new ClientException(OpenApiGatewayErrorCode.OPENAPI_SCOPE_INSUFFICIENT);
            }
        }

        Set<Long> allowedTenants = context.getOpenApiAllowedTenantIds();
        switch (access.tenantScope()) {
            case KEY_SELF, GLOBAL_CATALOG, FILTERED_TENANT_LIST -> {
                // 自检、全局目录直接放行；租户列表由控制器按 allowedTenants 做只读交集过滤。
            }
            case ACCOUNT_UNSCOPED -> {
                if (allowedTenants != null) {
                    recordMetric("tenant_scope_restricted");
                    log.warn("[openapi-authz] 租户受限密钥禁止访问跨租户个人接口: requestId={}, keyId={}, route={}, requiredScope={}",
                            requestId, context.getOpenApiKeyId(), route, requiredScope);
                    throw new ClientException(OpenApiGatewayErrorCode.OPENAPI_TENANT_NOT_ALLOWED);
                }
            }
            case PATH_TENANT -> {
                if (allowedTenants != null) {
                    Long pathTenantId = resolvePathTenantId(request, access.tenantPathVariable());
                    if (pathTenantId == null) {
                        throw new ClientException("请求参数格式不正确", BaseErrorCode.CLIENT_ERROR);
                    }
                    if (!allowedTenants.contains(pathTenantId)) {
                        recordMetric("tenant_denied");
                        log.warn("[openapi-authz] 拒绝非白名单租户访问: requestId={}, keyId={}, route={}, requiredScope={}",
                                requestId, context.getOpenApiKeyId(), route, requiredScope);
                        throw new ClientException(OpenApiGatewayErrorCode.OPENAPI_TENANT_NOT_ALLOWED);
                    }
                }
            }
        }

        recordMetric("allowed");
        return true;
    }

    @SuppressWarnings("unchecked")
    private Long resolvePathTenantId(HttpServletRequest request, String variableName) {
        Object attr = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (!(attr instanceof Map<?, ?> variables)) {
            return null;
        }
        Object raw = variables.get(variableName);
        if (!(raw instanceof String text)) {
            return null;
        }
        String trimmed = text.trim();
        if (!POSITIVE_LONG_PATTERN.matcher(trimmed).matches()) {
            return null;
        }
        try {
            long value = Long.parseLong(trimmed);
            return value > 0L ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String routePattern(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern instanceof String route ? route : "<unmatched>";
    }

    private void recordMetric(String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC_AUTHZ, "outcome", outcome).increment();
        }
    }
}
