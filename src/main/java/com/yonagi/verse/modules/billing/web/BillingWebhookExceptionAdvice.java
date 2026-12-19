package com.yonagi.verse.modules.billing.web;

import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;

/**
 * 支付 Webhook 专属最高优先级异常处理器。
 *
 * <p>彻底隔离 {@code GlobalExceptionHandler}，杜绝任何 Webhook 协议或系统异常被包装为
 * HTTP 200 JSON 导致上游误判回调成功并停止重试。</p>
 */
@Slf4j
@RestControllerAdvice(assignableTypes = BillingWebhookController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class BillingWebhookExceptionAdvice {

    private static final MediaType PLAIN_UTF8 = MediaType.parseMediaType("text/plain;charset=UTF-8");
    private static final MediaType JSON_UTF8 = MediaType.parseMediaType("application/json;charset=UTF-8");

    /** 原始请求体超出硬上限 -> HTTP 413。 */
    @ExceptionHandler(BoundedRequestBodyReader.PayloadTooLargeException.class)
    public ResponseEntity<String> payloadTooLarge(HttpServletRequest request,
                                                  BoundedRequestBodyReader.PayloadTooLargeException ex) {
        log.warn("billing_webhook_payload_too_large path={} limit={}",
                sanitizeForLog(request.getServletPath()), ex.maxBytes());
        return formatError(request, 413, "PAYLOAD_TOO_LARGE");
    }

    /** 协议方法错误 -> HTTP 405。 */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<String> methodNotAllowed(HttpServletRequest request) {
        return formatError(request, 405, "METHOD_NOT_ALLOWED");
    }

    /** 媒体类型不支持 -> HTTP 415。 */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<String> unsupportedMediaType(HttpServletRequest request) {
        return formatError(request, 415, "UNSUPPORTED_MEDIA_TYPE");
    }

    /** 绑定参数错误 -> HTTP 400。 */
    @ExceptionHandler(ServletRequestBindingException.class)
    public ResponseEntity<String> bindingError(HttpServletRequest request) {
        return formatError(request, 400, "INVALID_WEBHOOK_REQUEST");
    }

    /** 流读取或未知内部运行时故障 -> HTTP 500 触发上游退避重试。 */
    @ExceptionHandler({IOException.class, RuntimeException.class})
    public ResponseEntity<String> internalFailure(HttpServletRequest request, Exception ex) {
        log.error("billing_webhook_unhandled_failure path={} type={}",
                sanitizeForLog(request.getServletPath()), ex.getClass().getSimpleName(), ex);
        return formatError(request, 500, "INTERNAL_RETRYABLE_ERROR");
    }

    private static String sanitizeForLog(String value) {
        if (value == null) {
            return "null";
        }
        return value.replace('\r', '_').replace('\n', '_');
    }

    private ResponseEntity<String> formatError(HttpServletRequest request, int status, String reason) {
        String path = request.getRequestURI();
        if (path == null || path.isBlank()) {
            path = request.getServletPath();
        }
        if (path != null && path.endsWith("/" + PaymentProviderType.ALIPAY.pathKey())) {
            return ResponseEntity.status(status).contentType(PLAIN_UTF8).body("failure");
        }
        return ResponseEntity.status(status)
                .contentType(JSON_UTF8)
                .body("{\"received\":false,\"reason\":\"" + reason + "\"}");
    }
}
