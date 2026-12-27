package com.yonagi.verse.common.security;

import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.ServerException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * API Key 认证过滤器 — 仅处理 /api/v1/openai/** 与 /api/v1/rerank，
 * 委托 {@link ApiKeyAuthPort} 核验状态与有效期并写入 {@link UserContext}。
 *
 * <p>失败时返回 OpenAI 兼容错误格式（非 Result 包装）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final String OPENAI_PATH_PREFIX = "/api/v1/openai";
    private static final String AUTH_HEADER = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final ErrorDetail INVALID_API_KEY = new ErrorDetail(
            BaseErrorCode.API_KEY_INVALID.message(), "invalid_request_error", "invalid_api_key");
    private static final ErrorDetail AUTHENTICATION_UNAVAILABLE = new ErrorDetail(
            "Authentication temporarily unavailable", "server_error", "authentication_unavailable");

    private final ApiKeyAuthPort apiKeyAuth;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        return !(path.startsWith(OPENAI_PATH_PREFIX + "/") || "/api/v1/rerank".equals(path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String token = extractToken(request);
        if (!StringUtils.hasText(token)) {
            writeOpenAiError(response, HttpServletResponse.SC_UNAUTHORIZED, INVALID_API_KEY);
            return;
        }

        ApiKeyAuthPort.AuthenticatedApiKey apiKey;
        try {
            apiKey = apiKeyAuth.authenticateAndRecordUsage(token);
        } catch (ServerException | DataAccessException error) {
            writeOpenAiError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, AUTHENTICATION_UNAVAILABLE);
            return;
        }
        if (apiKey == null) {
            writeOpenAiError(response, HttpServletResponse.SC_UNAUTHORIZED, INVALID_API_KEY);
            return;
        }

        UserContext ctx = new UserContext()
                .setUserId(apiKey.userId())
                .setAuthType(AuthTypeEnum.API_KEY)
                .setCurrentTenantId(apiKey.tenantId())
                .setApiKeyId(apiKey.apiKeyId())
                .setApiKeyRateLimitRpm(apiKey.rateLimitRpm())
                .setApiKeyRateLimitTpm(apiKey.rateLimitTpm());
        UserContextHolder.set(ctx);
        // API Key 路由也建立 Spring Security 认证，供精确路径和后续安全规则统一识别。
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(ctx, null, List.of()));

        try {
            filterChain.doFilter(request, response);
        } finally {
            UserContextHolder.clear();
            SecurityContextHolder.clearContext();
        }
    }

    private String extractToken(HttpServletRequest request) {
        String header = request.getHeader(AUTH_HEADER);
        if (StringUtils.hasText(header) && header.startsWith(BEARER_PREFIX)) {
            return header.substring(BEARER_PREFIX.length());
        }
        return null;
    }

    private void writeOpenAiError(HttpServletResponse response, int status, ErrorDetail error) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON.toJSONString(new ErrorEnvelope(error)));
    }

    private record ErrorEnvelope(ErrorDetail error) {
    }

    private record ErrorDetail(String message, String type, String code) {
    }
}
