package com.yonagi.verse.common.web;

import jakarta.servlet.http.HttpServletRequest;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * OpenAPI 全链路请求追踪 ID（{@code X-Request-Id} / {@code Result.requestId} / SLF4J MDC）工具。
 */
public final class OpenApiRequestIds {

    /** 开放平台请求追踪 HTTP 头名称。 */
    public static final String HEADER_NAME = "X-Request-Id";

    /** 当前请求上下文属性键。 */
    public static final String REQUEST_ATTR = "verse.openapi.requestId";

    /** SLF4J MDC 追踪键名。 */
    public static final String MDC_KEY = "requestId";

    private static final String GENERATED_PREFIX = "req_";
    private static final int GENERATED_HEX_LENGTH = 24;
    private static final Pattern VALID_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");

    private OpenApiRequestIds() {
    }

    /**
     * 获取当前请求已绑定的 {@code requestId}；若尚未绑定则校验客户端 {@code X-Request-Id} 头或生成新 ID 并缓存于请求属性。
     *
     * @param request HTTP 请求
     * @return 非空且字符合规的请求追踪 ID
     */
    public static String resolveOrCreate(HttpServletRequest request) {
        if (request == null) {
            return generate();
        }
        Object existing = request.getAttribute(REQUEST_ATTR);
        if (existing instanceof String id && isValid(id)) {
            return id.replace('\r', '_').replace('\n', '_');
        }
        String header = request.getHeader(HEADER_NAME);
        String resolved = isValid(header) ? header.replace('\r', '_').replace('\n', '_') : generate();
        request.setAttribute(REQUEST_ATTR, resolved);
        return resolved;
    }

    /**
     * 读取当前请求追踪 ID（语义同 {@link #resolveOrCreate(HttpServletRequest)}）。
     *
     * @param request HTTP 请求
     * @return 请求追踪 ID
     */
    public static String current(HttpServletRequest request) {
        return resolveOrCreate(request);
    }

    /**
     * 判断外部传入的请求追踪 ID 是否符合安全字符白名单。
     *
     * @param candidate 候选追踪 ID
     * @return 合规返回 {@code true}
     */
    public static boolean isValid(String candidate) {
        return candidate != null && VALID_PATTERN.matcher(candidate).matches();
    }

    private static String generate() {
        String compact = UUID.randomUUID().toString().replace("-", "");
        return GENERATED_PREFIX + compact.substring(0, GENERATED_HEX_LENGTH);
    }
}
