package com.yonagi.verse.common.security;

import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.enums.PermissionEnum;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.common.util.LogSanitizer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * JWT 认证过滤器 — 从请求头提取 Token，通过安全端口校验会话、解析活动租户并写入认证上下文。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String AUTH_HEADER = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";

    private final SessionAuthPort sessions;
    private final TenantContextPort tenantContext;
    private final ScopedSessionAuthPort scopedSessions;

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        // SSE 完成时会异步重新派发；该派发仍需重建 JWT 认证上下文。
        return false;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        // 支付商异步回调走渠道密码学验签，绝不因代理或上游附带无关 Authorization 头被 JWT 误拦。
        if (path.startsWith("/api/v1/billing/webhooks/")) {
            return true;
        }
        // 开放平台只读 OpenAPI 契约元数据端点不依赖登录态，跳过 JWT 过滤避免游离认证头误拒。
        if (HttpMethod.GET.matches(request.getMethod()) && OpenApiPaths.isSpecPath(path)) {
            return true;
        }
        // /openapi 与 /openapi/** 走独立 OpenApiAuthenticationFilter，绝不落入 JWT 过滤链。
        if (OpenApiPaths.isOpenApiPath(request)) {
            return true;
        }
        // /ws 走 WebSocket 握手认证；/api/v1/openai/** 与 /api/v1/rerank 走 API Key 认证
        if (path.startsWith("/ws") || path.startsWith("/api/v1/openai/") || "/api/v1/rerank".equals(path)) {
            String token = extractToken(request);
            return token == null || !scopedSessions.supportsCredential(token);
        }
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String token = extractToken(request);
        String path = request.getServletPath();
        boolean handoff = scopedSessions.isHandoffPath(path);
        if (scopedSessions.requiresNoStore(path)) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        }

        if (token == null) {
            // 无 Token → 放行，由 SecurityConfig 处理认证要求
            filterChain.doFilter(request, response);
            return;
        }
        // OpenAPI 密钥禁止访问控制台 /api/v1/**，查库前直接快拒 401。
        if (OpenApiPaths.isOpenApiKeyToken(token)) {
            log.warn("拒绝使用 OpenAPI Key 访问非开放平台接口: method={}, path={}",
                    LogSanitizer.sanitize(request.getMethod()), LogSanitizer.sanitize(path));
            writeErrorResponse(response, HttpServletResponse.SC_UNAUTHORIZED, BaseErrorCode.TOKEN_INVALID);
            return;
        }

        AuthenticatedSession identity;
        boolean scoped = scopedSessions.supportsCredential(token);
        try {
            identity = scoped
                    ? scopedSessions.authenticateScoped(token, request.getMethod(), path)
                    : sessions.authenticateSession(token);
        } catch (ClientException e) {
            writeErrorResponse(response, HttpServletResponse.SC_UNAUTHORIZED,
                    BaseErrorCode.TOKEN_EXPIRED.code().equals(e.getErrorCode())
                            ? BaseErrorCode.TOKEN_EXPIRED : BaseErrorCode.TOKEN_INVALID);
            return;
        } catch (DataAccessException | ServerException e) {
            if (!scoped && !handoff) {
                throw e;
            }
            log.warn("受限会话认证依赖不可用: type={}", e.getClass().getSimpleName());
            writeErrorResponse(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, BaseErrorCode.SERVICE_ERROR);
            return;
        }

        try {
            Long userId = identity.userId();
            // 每次请求均以数据库状态端口为权威来源，切换租户后无需重新签发 JWT。
            boolean accountScoped = path.equals("/api/v1/skills") || path.startsWith("/api/v1/skills/")
                    || OpenApiPaths.isConsoleKeyPath(path)
                    || scopedSessions.isAccountScopedPath(path);
            if (handoff && !scoped) {
                request.setAttribute(scopedSessions.parentIdentityAttribute(),
                        scopedSessions.toParentIdentityAttribute(identity));
            }
            TenantContextPort.ActiveTenant tenantState = accountScoped
                    ? TenantContextPort.ActiveTenant.EMPTY
                    : tenantContext.resolveActiveTenant(userId);
            Long activeTenantId = tenantState == null ? null : tenantState.tenantId();
            RoleEnum role = parseRole(tenantState == null ? null : tenantState.role(), userId, activeTenantId);
            Set<PermissionEnum> permissions = role != null
                    ? role.getPermissions()
                    : Collections.emptySet();

            // 构建 UserContext
            UserContext ctx = new UserContext()
                    .setUserId(userId)
                    .setUsername(identity.username())
                    .setTokenHash(identity.tokenHash())
                    .setAuthType(AuthTypeEnum.JWT)
                    .setCurrentTenantId(activeTenantId)
                    .setRole(role != null ? role.name() : null)
                    .setAuthorities(permissions.stream().map(PermissionEnum::getCode).toList());
            UserContextHolder.set(ctx);

            // 构建 Spring Security Authentication（让 @PreAuthorize 生效）
            List<GrantedAuthority> authorities = new ArrayList<>();
            permissions.forEach(p ->
                    authorities.add(new SimpleGrantedAuthority(p.getCode())));
            if (role != null) {
                authorities.add(new SimpleGrantedAuthority("ROLE_" + role.name()));
            }

            UsernamePasswordAuthenticationToken authentication =
                    new UsernamePasswordAuthenticationToken(ctx, null, authorities);
            SecurityContextHolder.getContext().setAuthentication(authentication);

            filterChain.doFilter(request, response);
        } finally {
            UserContextHolder.clear();
            SecurityContextHolder.clearContext();
        }
    }

    private RoleEnum parseRole(String role, Long userId, Long tenantId) {
        if (role == null) {
            return null;
        }
        try {
            return RoleEnum.valueOf(role);
        } catch (IllegalArgumentException e) {
            log.warn("用户 {} 在租户 {} 中的角色未知: {}", userId, tenantId, role);
            return null;
        }
    }

    private String extractToken(HttpServletRequest request) {
        String header = request.getHeader(AUTH_HEADER);
        if (StringUtils.hasText(header) && header.startsWith(BEARER_PREFIX)) {
            return header.substring(BEARER_PREFIX.length());
        }
        return null;
    }

    private void writeErrorResponse(HttpServletResponse response, int status, BaseErrorCode errorCode)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        Result<Void> result = Results.failure(errorCode.code(), errorCode.message());
        response.getWriter().write(JSON.toJSONString(result));
    }
}
