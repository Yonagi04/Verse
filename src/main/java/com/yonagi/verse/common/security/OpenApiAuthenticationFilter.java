package com.yonagi.verse.common.security;

import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.common.convention.errorcode.IErrorCode;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.util.LogSanitizer;
import com.yonagi.verse.common.web.OpenApiRequestIds;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * OpenAPI 开放平台鉴权与限流过滤器。
 *
 * <p>仅拦截 {@code /openapi} 与 {@code /openapi/**} 路径：解析/生成 {@code X-Request-Id}、
 * 预检 {@code vok_} 凭证格式、委托 {@link OpenApiKeyAuthPort} 核验密钥实时状态/用户状态/分桶限流，
 * 并写入无状态 {@link UserContext}（不填充 {@code currentTenantId}，避免污染或依赖前端活跃租户）。</p>
 */
@Slf4j
@Component
public class OpenApiAuthenticationFilter extends OncePerRequestFilter {

    private static final String AUTH_HEADER = HttpHeaders.AUTHORIZATION;
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String RATE_LIMIT_HEADER = "X-RateLimit-Limit";
    private static final String RATE_REMAINING_HEADER = "X-RateLimit-Remaining";
    private static final String RATE_RESET_HEADER = "X-RateLimit-Reset";
    private static final String RETRY_AFTER_HEADER = HttpHeaders.RETRY_AFTER;
    private static final String METRIC_AUTH = "verse.openapi.auth.total";
    private static final Pattern KEY_FORMAT_PATTERN = Pattern.compile("^vok_[0-9a-f]{64}$");

    private final OpenApiKeyAuthPort openApiKeyAuth;
    private final MeterRegistry meterRegistry;
    private final boolean enabled;

    @Autowired
    public OpenApiAuthenticationFilter(OpenApiKeyAuthPort openApiKeyAuth,
                                       MeterRegistry meterRegistry,
                                       @Value("${verse.openapi.enabled:true}") boolean enabled) {
        this.openApiKeyAuth = openApiKeyAuth;
        this.meterRegistry = meterRegistry;
        this.enabled = enabled;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !OpenApiPaths.isOpenApiPath(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String requestId = OpenApiRequestIds.resolveOrCreate(request);
        response.setHeader(OpenApiRequestIds.HEADER_NAME, requestId);
        MDC.put(OpenApiRequestIds.MDC_KEY, requestId);

        try {
            if (!enabled) {
                recordMetric("disabled");
                writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                        OpenApiGatewayErrorCode.OPENAPI_DISABLED, requestId);
                return;
            }

            String token = extractBearerToken(request);
            if (!StringUtils.hasText(token)) {
                recordMetric("missing");
                log.warn("[openapi-auth] 缺少密钥: requestId={}, method={}, path={}",
                        requestId, LogSanitizer.sanitize(request.getMethod()),
                        LogSanitizer.sanitize(OpenApiPaths.resolvePath(request)));
                writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                        OpenApiGatewayErrorCode.OPENAPI_KEY_MISSING, requestId);
                return;
            }

            if (!KEY_FORMAT_PATTERN.matcher(token).matches()) {
                recordMetric("invalid");
                log.warn("[openapi-auth] 密钥格式非法或凭证混用: requestId={}, method={}, path={}",
                        requestId, LogSanitizer.sanitize(request.getMethod()),
                        LogSanitizer.sanitize(OpenApiPaths.resolvePath(request)));
                writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                        OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID, requestId);
                return;
            }

            String clientIp = OpenApiClientIpResolver.resolve(request);
            boolean writeMethod = isWriteMethod(request.getMethod());
            OpenApiKeyAuthPort.AuthResult result;
            try {
                result = openApiKeyAuth.authenticate(token, writeMethod, clientIp);
            } catch (ServerException | DataAccessException ex) {
                recordMetric("unavailable");
                log.warn("[openapi-auth] 鉴权基础设施不可用: requestId={}, type={}",
                        requestId, ex.getClass().getSimpleName());
                writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                        OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE, requestId);
                return;
            }

            if (result == null || result.outcome() == null) {
                recordMetric("unavailable");
                writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                        OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE, requestId);
                return;
            }

            applyRateLimitHeaders(response, result.rateLimit());

            switch (result.outcome()) {
                case SUCCESS -> {
                    recordMetric("success");
                    UserContext ctx = new UserContext()
                            .setUserId(result.userId())
                            .setUsername(result.username())
                            .setAuthType(AuthTypeEnum.OPENAPI_KEY)
                            .setOpenApiKeyId(result.openApiKeyId())
                            .setOpenApiLegacyFullAccess(result.legacyFullAccess())
                            .setOpenApiScopes(result.scopes())
                            .setOpenApiAllowedTenantIds(result.allowedTenantIds())
                            .setAuthorities(List.of());
                    UserContextHolder.set(ctx);
                    SecurityContextHolder.getContext().setAuthentication(
                            new UsernamePasswordAuthenticationToken(ctx, null, List.of()));
                    filterChain.doFilter(request, response);
                }
                case EXPIRED -> {
                    recordMetric("expired");
                    log.warn("[openapi-auth] 密钥已过期: requestId={}, keyId={}, keyPrefix={}, ip={}",
                            requestId, result.openApiKeyId(), result.keyPrefix(), clientIp);
                    writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                            OpenApiGatewayErrorCode.OPENAPI_KEY_EXPIRED, requestId);
                }
                case USER_INACTIVE -> {
                    recordMetric("user_inactive");
                    log.warn("[openapi-auth] 归属用户已停用: requestId={}, keyId={}, keyPrefix={}, ip={}",
                            requestId, result.openApiKeyId(), result.keyPrefix(), clientIp);
                    writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                            OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID, requestId);
                }
                case INVALID -> {
                    recordMetric("invalid");
                    log.warn("[openapi-auth] 密钥无效或已吊销: requestId={}, keyId={}, keyPrefix={}, ip={}",
                            requestId, result.openApiKeyId(), result.keyPrefix(), clientIp);
                    writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                            OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID, requestId);
                }
                case RATE_LIMITED -> {
                    recordMetric("rate_limited");
                    long retryAfter = result.rateLimit() == null
                            ? 60L
                            : Math.max(1L, result.rateLimit().resetSeconds());
                    response.setHeader(RETRY_AFTER_HEADER, String.valueOf(retryAfter));
                    log.warn("[openapi-auth] 触发限流: requestId={}, keyId={}, keyPrefix={}, write={}, ip={}",
                            requestId, result.openApiKeyId(), result.keyPrefix(), writeMethod, clientIp);
                    writeError(response, 429, OpenApiGatewayErrorCode.OPENAPI_RATE_LIMITED, requestId);
                }
                case UNAVAILABLE -> {
                    recordMetric("unavailable");
                    log.warn("[openapi-auth] 鉴权或限流暂不可用: requestId={}, keyId={}",
                            requestId, result.openApiKeyId());
                    writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                            OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE, requestId);
                }
            }
        } finally {
            UserContextHolder.clear();
            SecurityContextHolder.clearContext();
            MDC.remove(OpenApiRequestIds.MDC_KEY);
        }
    }

    private String extractBearerToken(HttpServletRequest request) {
        String header = request.getHeader(AUTH_HEADER);
        if (StringUtils.hasText(header) && header.startsWith(BEARER_PREFIX)) {
            return header.substring(BEARER_PREFIX.length()).trim();
        }
        return null;
    }

    private boolean isWriteMethod(String method) {
        if (method == null) {
            return true;
        }
        return !(HttpMethod.GET.matches(method)
                || HttpMethod.HEAD.matches(method)
                || HttpMethod.OPTIONS.matches(method));
    }

    private void applyRateLimitHeaders(HttpServletResponse response, OpenApiKeyAuthPort.RateLimitInfo rateLimit) {
        if (rateLimit == null) {
            return;
        }
        response.setHeader(RATE_LIMIT_HEADER, String.valueOf(rateLimit.limit()));
        response.setHeader(RATE_REMAINING_HEADER, String.valueOf(Math.max(0, rateLimit.remaining())));
        response.setHeader(RATE_RESET_HEADER, String.valueOf(Math.max(1L, rateLimit.resetSeconds())));
    }

    private void writeError(HttpServletResponse response, int status, IErrorCode errorCode, String requestId)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        Result<Void> result = Results.failure(errorCode.code(), errorCode.message()).setRequestId(requestId);
        response.getWriter().write(JSON.toJSONString(result));
    }

    private void recordMetric(String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC_AUTH, "outcome", outcome).increment();
        }
    }
}
