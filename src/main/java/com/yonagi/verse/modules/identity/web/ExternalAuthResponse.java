package com.yonagi.verse.modules.identity.web;

import com.yonagi.verse.modules.identity.infra.config.ExternalAuthProperties;
import com.yonagi.verse.common.util.DeviceUtil;
import com.yonagi.verse.modules.identity.service.ExternalAuthCookieOutput;
import com.yonagi.verse.modules.identity.service.ExternalAuthHttpContext;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** 外部认证的请求快照、Cookie 和跳转响应适配，避免协议对象进入用例。 */
@Component
@RequiredArgsConstructor
public class ExternalAuthResponse {
    private static final String COOKIE_PATH = "/api/v1";

    private final ExternalAuthProperties properties;

    public ExternalAuthHttpContext request(HttpServletRequest request) {
        Map<String, String> parameters = new LinkedHashMap<>();
        if (request.getParameterMap() != null) {
            request.getParameterMap().forEach((name, values) -> {
                if (values != null && values.length > 0) {
                    parameters.put(name, values[0]);
                }
            });
        }
        List<ExternalAuthHttpContext.CookieEntry> cookies = new ArrayList<>();
        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                cookies.add(new ExternalAuthHttpContext.CookieEntry(cookie.getName(), cookie.getValue()));
            }
        }
        return new ExternalAuthHttpContext(
                DeviceUtil.getClientIp(request),
                request.getHeader("User-Agent"),
                request.getHeader("Origin"),
                request.getContentType(),
                request.getHeader("X-Requested-With"),
                request.getHeader("X-External-Flow-Token"),
                request.getHeader("Authorization"),
                parameters,
                cookies);
    }

    ExternalAuthCookieOutput cookies(HttpServletResponse response) {
        return (name, value, ttl) -> {
            ResponseCookie cookie = ResponseCookie.from(name, value)
                    .httpOnly(true)
                    .secure(properties.getFrontendOrigin().startsWith("https://"))
                    .sameSite("Lax")
                    .path(COOKIE_PATH)
                    .maxAge(ttl)
                    .build();
            response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        };
    }

    ResponseEntity<Void> redirect(HttpServletResponse response, Supplier<String> destination) {
        // 回调清理失败也沿用已声明的 303，异常映射负责响应体。
        response.setStatus(HttpStatus.SEE_OTHER.value());
        return ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, destination.get()).build();
    }
}
