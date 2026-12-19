package com.yonagi.verse.modules.billing.infra.provider;

import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 基于有界原始字节流解码 {@code application/x-www-form-urlencoded} 表单参数，
 * 避免调用 {@code HttpServletRequest.getParameterMap()} 绕过流上限或耗尽原始请求体。
 */
public final class FormUrlEncodedDecoder {

    private static final int MAX_FIELDS = 128;

    private FormUrlEncodedDecoder() {
    }

    /**
     * 解码表单原始字节为有序键值对（支付宝同一键多值按逗号拼接符合官方验签约定）。
     *
     * @param rawBody  原始字节体
     * @param encoding 字符集名称，空白或非法时回退 UTF-8
     * @return 解码后的键值映射
     */
    public static Map<String, String> decode(byte[] rawBody, String encoding) {
        Map<String, String> result = new LinkedHashMap<>();
        if (rawBody == null || rawBody.length == 0) {
            return result;
        }
        Charset charset = resolveCharset(encoding);
        String body = new String(rawBody, charset);
        String[] pairs = body.split("&");
        if (pairs.length > MAX_FIELDS) {
            throw new IllegalArgumentException("表单字段数量超出上限");
        }
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int idx = pair.indexOf('=');
            String rawKey = idx >= 0 ? pair.substring(0, idx) : pair;
            String rawValue = idx >= 0 ? pair.substring(idx + 1) : "";
            String key = URLDecoder.decode(rawKey, charset);
            String value = URLDecoder.decode(rawValue, charset);
            result.merge(key, value, (prev, curr) -> prev + "," + curr);
        }
        return result;
    }

    private static Charset resolveCharset(String encoding) {
        if (encoding == null || encoding.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(encoding.trim());
        } catch (IllegalArgumentException ignored) {
            return StandardCharsets.UTF_8;
        }
    }
}
