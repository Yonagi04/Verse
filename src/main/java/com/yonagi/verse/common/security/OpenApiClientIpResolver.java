package com.yonagi.verse.common.security;

import com.google.common.net.InetAddresses;
import jakarta.servlet.http.HttpServletRequest;

/**
 * OpenAPI 来源 IP 清洗解析器。
 *
 * <p>剔除控制字符、使用 {@link InetAddresses#isInetAddress(String)} 做无 DNS 校验，
 * 非法代理头自动回退至 {@code remoteAddr}，并强制截断至 64 字符以内以防日志注入与列宽越界。</p>
 */
public final class OpenApiClientIpResolver {

    /** 持久化与日志允许的最大 IP 字符长度，匹配 {@code t_openapi_key.last_used_ip VARCHAR(64)}。 */
    public static final int MAX_IP_LENGTH = 64;
    private static final String UNKNOWN = "unknown";

    private OpenApiClientIpResolver() {
    }

    /**
     * 从请求头与远端地址提取并清洗合法客户端 IP。
     *
     * @param request HTTP 请求
     * @return 清洗后的合法 IP 或 {@code "unknown"}，长度保证 {@code <= 64}
     */
    public static String resolve(HttpServletRequest request) {
        if (request == null) {
            return UNKNOWN;
        }
        String candidate = extractFirstForwarded(request.getHeader("X-Forwarded-For"));
        String validated = validateIp(candidate);
        if (validated != null) {
            return validated;
        }
        validated = validateIp(request.getHeader("X-Real-IP"));
        if (validated != null) {
            return validated;
        }
        validated = validateIp(request.getRemoteAddr());
        if (validated != null) {
            return validated;
        }
        return sanitizeFallback(request.getRemoteAddr());
    }

    private static String extractFirstForwarded(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        int comma = header.indexOf(',');
        return comma >= 0 ? header.substring(0, comma) : header;
    }

    private static String validateIp(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_IP_LENGTH || containsControlChar(trimmed)) {
            return null;
        }
        String normalized = stripBrackets(trimmed);
        if (!InetAddresses.isInetAddress(normalized)) {
            return null;
        }
        return normalized.length() <= MAX_IP_LENGTH ? normalized : normalized.substring(0, MAX_IP_LENGTH);
    }

    private static String stripBrackets(String value) {
        if (value.startsWith("[") && value.endsWith("]") && value.length() > 2) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static boolean containsControlChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static String sanitizeFallback(String raw) {
        if (raw == null || raw.isBlank()) {
            return UNKNOWN;
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_IP_LENGTH));
        for (int i = 0; i < raw.length() && sb.length() < MAX_IP_LENGTH; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7F && !Character.isWhitespace(c)) {
                sb.append(c);
            }
        }
        return sb.isEmpty() ? UNKNOWN : sb.toString();
    }
}
