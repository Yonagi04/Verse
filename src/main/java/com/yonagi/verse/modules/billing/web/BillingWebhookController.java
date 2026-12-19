package com.yonagi.verse.modules.billing.web;

import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAck;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.service.BillingWebhookService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 支付供应商异步回调协议兼容控制器（协议兼容例外：返回上游要求的原始响应体与精确 HTTP 状态码，不包 {@code Result<T>}）。
 *
 * <p>禁止使用 {@code @RequestBody} 与 {@code getParameterMap()}，直接通过
 * {@link BoundedRequestBodyReader} 对原始输入流执行 256 KiB 硬截断读取，再转为纯值对象交由 Service 处理。</p>
 * <p>将 {@code POST} 主入口与非 {@code POST} 拒单入口同路径显式拆分，确保非 POST 请求仍绑定本控制器并由
 * {@link BillingWebhookExceptionAdvice} 返回精确 HTTP 405，避免方法匹配前置异常漏入全局处理器被包为 HTTP 200。</p>
 */
@RestController
@RequestMapping("/api/v1/billing/webhooks")
@RequiredArgsConstructor
public class BillingWebhookController {

    private final BillingWebhookService webhookService;
    private final BillingProperties properties;

    /** 接收并处理各支付渠道异步通知回调（仅接受 POST）。 */
    @PostMapping("/{provider}")
    public ResponseEntity<String> receiveWebhook(@PathVariable String provider,
                                                 HttpServletRequest request)
            throws IOException {
        int maxBytes = Math.max(1024, properties.getWebhookMaxBodyBytes());
        byte[] rawBody = BoundedRequestBodyReader.readBounded(request.getInputStream(), maxBytes);
        GatewayWebhookRequest webhookRequest = new GatewayWebhookRequest(
                provider,
                rawBody,
                request.getContentType(),
                request.getCharacterEncoding(),
                extractLowercaseHeaders(request));

        GatewayWebhookAck ack = webhookService.handleWebhook(webhookRequest);
        return ResponseEntity.status(ack.httpStatus())
                .contentType(MediaType.parseMediaType(ack.contentType()))
                .body(ack.body());
    }

    /** 显式拒绝非 POST 回调请求，交由 {@link BillingWebhookExceptionAdvice} 输出精确 HTTP 405。 */
    @RequestMapping(
            value = "/{provider}",
            method = {
                    RequestMethod.GET,
                    RequestMethod.HEAD,
                    RequestMethod.PUT,
                    RequestMethod.PATCH,
                    RequestMethod.DELETE,
                    RequestMethod.OPTIONS,
                    RequestMethod.TRACE
            })
    public ResponseEntity<String> rejectUnsupportedMethod(HttpServletRequest request)
            throws HttpRequestMethodNotSupportedException {
        throw new HttpRequestMethodNotSupportedException(
                request.getMethod(), List.of(HttpMethod.POST.name()));
    }

    private static Map<String, String> extractLowercaseHeaders(HttpServletRequest request) {
        Map<String, String> headers = new LinkedHashMap<>();
        Enumeration<String> names = request.getHeaderNames();
        if (names == null) {
            return headers;
        }
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (name != null) {
                headers.put(name.toLowerCase(Locale.ROOT), request.getHeader(name));
            }
        }
        return headers;
    }
}
