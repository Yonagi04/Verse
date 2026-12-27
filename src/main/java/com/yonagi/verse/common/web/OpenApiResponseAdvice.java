package com.yonagi.verse.common.web;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * 为 {@link OpenApiEndpoint} 控制器统一填充 {@code Result.requestId} 与 {@code X-Request-Id} 响应头。
 */
@RestControllerAdvice(annotations = OpenApiEndpoint.class)
public class OpenApiResponseAdvice implements ResponseBodyAdvice<Object> {

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body,
                                  MethodParameter returnType,
                                  MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  ServerHttpRequest request,
                                  ServerHttpResponse response) {
        HttpServletRequest servletRequest = request instanceof ServletServerHttpRequest servlet
                ? servlet.getServletRequest()
                : null;
        String requestId = OpenApiRequestIds.current(servletRequest);
        if (!response.getHeaders().containsKey(OpenApiRequestIds.HEADER_NAME)) {
            response.getHeaders().set(OpenApiRequestIds.HEADER_NAME, requestId);
        }
        if (body instanceof Result<?> result && (result.getRequestId() == null || result.getRequestId().isBlank())) {
            result.setRequestId(requestId);
        }
        return body;
    }
}
