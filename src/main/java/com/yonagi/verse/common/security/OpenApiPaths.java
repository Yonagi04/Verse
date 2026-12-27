package com.yonagi.verse.common.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.StringUtils;

/**
 * OpenAPI 开放平台路径与凭证前缀匹配工具，供过滤器、安全兜底处理器与异常处理统一复用。
 */
public final class OpenApiPaths {

    /** 开放平台一级路由前缀。 */
    public static final String PREFIX = "/openapi";

    /** 开放平台带斜杠路由前缀。 */
    public static final String PREFIX_SLASH = "/openapi/";

    /** 控制台 OpenAPI 密钥管理路由前缀（账号级，JWT 鉴权）。 */
    public static final String CONSOLE_KEY_PREFIX = "/api/v1/openapi-keys";

    /** 开放平台 OpenAPI 3.0 契约 JSON 公开只读路由（仅 GET 放行，零业务数据）。 */
    public static final String SPEC_PATH = "/api/v1/openapi-docs/spec";

    /** OpenAPI Key 明文前缀，用于查库前零成本识别凭证类别。 */
    public static final String KEY_TOKEN_PREFIX = "vok_";

    private OpenApiPaths() {
    }

    /**
     * 判断请求是否命中开放平台路径（同时覆盖 {@code /openapi} 与 {@code /openapi/**}）。
     *
     * @param request HTTP 请求
     * @return 命中开放平台路径返回 {@code true}
     */
    public static boolean isOpenApiPath(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String path = resolvePath(request);
        return isOpenApiPath(path);
    }

    /**
     * 判断路径字符串是否属于开放平台路径。
     *
     * @param path 规范化请求路径
     * @return 命中开放平台路径返回 {@code true}
     */
    public static boolean isOpenApiPath(String path) {
        return PREFIX.equals(path) || (path != null && path.startsWith(PREFIX_SLASH));
    }

    /**
     * 判断路径是否属于控制台个人中心 OpenAPI 密钥管理接口（账号级，无需加载当前活跃租户）。
     *
     * @param path 请求路径
     * @return 命中密钥管理路径返回 {@code true}
     */
    public static boolean isConsoleKeyPath(String path) {
        return CONSOLE_KEY_PREFIX.equals(path) || (path != null && path.startsWith(CONSOLE_KEY_PREFIX + "/"));
    }

    /**
     * 判断路径是否属于开放平台 OpenAPI 3.0 契约公开端点。
     *
     * @param path 请求路径
     * @return 命中契约路径返回 {@code true}
     */
    public static boolean isSpecPath(String path) {
        return SPEC_PATH.equals(path);
    }

    /**
     * 判断 Bearer Token 是否携带 OpenAPI Key 前缀（{@code vok_}）。
     *
     * @param token 原始 Bearer Token
     * @return 带有 OpenAPI Key 前缀返回 {@code true}
     */
    public static boolean isOpenApiKeyToken(String token) {
        return token != null && token.startsWith(KEY_TOKEN_PREFIX);
    }

    /**
     * 提取稳定请求路径；{@code servletPath} 为空时回退至 {@code requestURI}（剥离 contextPath）。
     *
     * @param request HTTP 请求
     * @return 请求路径
     */
    public static String resolvePath(HttpServletRequest request) {
        String servletPath = request.getServletPath();
        if (StringUtils.hasText(servletPath)) {
            return servletPath;
        }
        String uri = request.getRequestURI();
        if (!StringUtils.hasText(uri)) {
            return "";
        }
        String contextPath = request.getContextPath();
        if (StringUtils.hasText(contextPath) && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }
}
