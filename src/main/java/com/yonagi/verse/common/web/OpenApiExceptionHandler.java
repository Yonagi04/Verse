package com.yonagi.verse.common.web;

import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.AbstractException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.Arrays;
import java.util.Optional;

/**
 * OpenAPI 开放平台专属全局异常处理器。
 *
 * <p>仅拦截标注 {@link OpenApiEndpoint} 的开放平台控制器，输出真实 HTTP 状态码与
 * 携带 {@code requestId} 的 {@link Result} 包装，完全不干扰控制台 {@code /api/v1/**} 响应契约。</p>
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(annotations = OpenApiEndpoint.class)
@RequiredArgsConstructor
public class OpenApiExceptionHandler {

    private static final int MAX_LOG_STACK_FRAMES = 12;

    private final OpenApiHttpStatusMapper statusMapper;

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Result<Void>> handleUnreadable(HttpServletRequest request,
                                                         HttpMessageNotReadableException ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof AbstractException business) {
                return handleAbstractException(request, business);
            }
            cause = cause.getCause();
        }
        log.warn("[openapi][{}] {} 请求体格式错误", request.getMethod(), routePattern(request));
        return buildResponse(request, HttpStatus.BAD_REQUEST, BaseErrorCode.CLIENT_ERROR.code(), "请求参数格式不正确");
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleMethodArgumentNotValid(HttpServletRequest request,
                                                                     MethodArgumentNotValidException ex) {
        BindingResult bindingResult = ex.getBindingResult();
        String message = Optional.ofNullable(bindingResult.getFieldError())
                .map(FieldError::getDefaultMessage)
                .filter(msg -> !msg.isBlank())
                .orElse("请求参数校验失败");
        log.warn("[openapi][{}] {} 参数校验失败: errorCount={}",
                request.getMethod(), routePattern(request), bindingResult.getErrorCount());
        return buildResponse(request, HttpStatus.BAD_REQUEST, BaseErrorCode.CLIENT_ERROR.code(), message);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<Result<Void>> handleMethodValidation(HttpServletRequest request,
                                                               HandlerMethodValidationException ex) {
        String message = ex.getAllErrors().stream()
                .map(MessageSourceResolvable::getDefaultMessage)
                .filter(msg -> msg != null && !msg.isBlank())
                .findFirst()
                .orElse("请求参数校验失败");
        log.warn("[openapi][{}] {} 方法参数校验失败: errorCount={}",
                request.getMethod(), routePattern(request), ex.getAllErrors().size());
        return buildResponse(request, HttpStatus.BAD_REQUEST, BaseErrorCode.CLIENT_ERROR.code(), message);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Result<Void>> handleConstraintViolation(HttpServletRequest request,
                                                                  ConstraintViolationException ex) {
        String message = ex.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .filter(msg -> msg != null && !msg.isBlank())
                .findFirst()
                .orElse("请求参数校验失败");
        log.warn("[openapi][{}] {} 约束校验失败: count={}",
                request.getMethod(), routePattern(request), ex.getConstraintViolations().size());
        return buildResponse(request, HttpStatus.BAD_REQUEST, BaseErrorCode.CLIENT_ERROR.code(), message);
    }

    @ExceptionHandler({
            MissingServletRequestParameterException.class,
            ServletRequestBindingException.class,
            MethodArgumentTypeMismatchException.class
    })
    public ResponseEntity<Result<Void>> handleBindingError(HttpServletRequest request, Exception ex) {
        log.warn("[openapi][{}] {} 请求参数绑定失败: type={}",
                request.getMethod(), routePattern(request), ex.getClass().getSimpleName());
        return buildResponse(request, HttpStatus.BAD_REQUEST, BaseErrorCode.CLIENT_ERROR.code(), "请求参数格式不正确");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Result<Void>> handleMethodNotSupported(HttpServletRequest request,
                                                                 HttpRequestMethodNotSupportedException ex) {
        OpenApiHttpStatusMapper.ResolvedError resolved = statusMapper.resolve(OpenApiGatewayErrorCode.OPENAPI_METHOD_NOT_ALLOWED);
        return buildResponse(request, resolved.status(), resolved.code(), resolved.message());
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Result<Void>> handleMediaTypeNotSupported(HttpServletRequest request,
                                                                    HttpMediaTypeNotSupportedException ex) {
        OpenApiHttpStatusMapper.ResolvedError resolved = statusMapper.resolve(OpenApiGatewayErrorCode.OPENAPI_MEDIA_TYPE_NOT_SUPPORTED);
        return buildResponse(request, resolved.status(), resolved.code(), resolved.message());
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public void handleMediaTypeNotAcceptable(HttpServletRequest request,
                                             HttpServletResponse response,
                                             HttpMediaTypeNotAcceptableException ex) throws IOException {
        // 直接写出 JSON 绕过响应内容协商，避免客户端携带 Accept: text/plain 或 application/xml 时二次触发 406 返回空体。
        OpenApiHttpStatusMapper.ResolvedError resolved = statusMapper.resolve(OpenApiGatewayErrorCode.OPENAPI_MEDIA_TYPE_NOT_ACCEPTABLE);
        writeDirectJson(request, response, resolved.status(), resolved.code(), resolved.message());
    }

    @ExceptionHandler(AbstractException.class)
    public ResponseEntity<Result<Void>> handleAbstractException(HttpServletRequest request, AbstractException ex) {
        OpenApiHttpStatusMapper.ResolvedError resolved = statusMapper.resolve(ex);
        if (resolved.status().is5xxServerError() || ex.getCause() != null) {
            logFailure(request, resolved.code(), ex);
        } else {
            log.warn("[openapi][{}] {} 业务请求拒绝: status={}, code={}, type={}",
                    request.getMethod(), routePattern(request), resolved.status().value(),
                    resolved.code(), ex.getClass().getSimpleName());
        }
        return buildResponse(request, resolved.status(), resolved.code(), resolved.message());
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<Result<Void>> handleAuthentication(HttpServletRequest request, AuthenticationException ex) {
        OpenApiHttpStatusMapper.ResolvedError resolved = statusMapper.resolve(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID);
        log.warn("[openapi][{}] {} 认证失败: type={}",
                request.getMethod(), routePattern(request), ex.getClass().getSimpleName());
        return buildResponse(request, resolved.status(), resolved.code(), resolved.message());
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Result<Void>> handleAccessDenied(HttpServletRequest request, AccessDeniedException ex) {
        log.warn("[openapi][{}] {} 权限不足", request.getMethod(), routePattern(request));
        return buildResponse(request, HttpStatus.FORBIDDEN, BaseErrorCode.CLIENT_ERROR.code(), "权限不足");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Result<Void>> handleResponseStatus(HttpServletRequest request, ResponseStatusException ex) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        HttpStatus effective = status != null ? status : HttpStatus.BAD_REQUEST;
        String message = ex.getReason() != null && !ex.getReason().isBlank() ? ex.getReason() : effective.getReasonPhrase();
        return buildResponse(request, effective, BaseErrorCode.CLIENT_ERROR.code(), message);
    }

    @ExceptionHandler(Throwable.class)
    public ResponseEntity<Result<Void>> handleThrowable(HttpServletRequest request, Throwable throwable) {
        FatalErrors.rethrowIfFatal(throwable);
        logFailure(request, BaseErrorCode.SERVICE_ERROR.code(), throwable);
        return buildResponse(request, HttpStatus.INTERNAL_SERVER_ERROR,
                BaseErrorCode.SERVICE_ERROR.code(), BaseErrorCode.SERVICE_ERROR.message());
    }

    private ResponseEntity<Result<Void>> buildResponse(HttpServletRequest request,
                                                       HttpStatus status,
                                                       String code,
                                                       String message) {
        String requestId = OpenApiRequestIds.current(request);
        Result<Void> body = Results.failure(code, message).setRequestId(requestId);
        HttpHeaders headers = new HttpHeaders();
        headers.set(OpenApiRequestIds.HEADER_NAME, requestId);
        return ResponseEntity.status(status).headers(headers).body(body);
    }

    private void writeDirectJson(HttpServletRequest request,
                                 HttpServletResponse response,
                                 HttpStatus status,
                                 String code,
                                 String message) throws IOException {
        String requestId = OpenApiRequestIds.current(request);
        Result<Void> body = Results.failure(code, message).setRequestId(requestId);
        response.setStatus(status.value());
        response.setHeader(OpenApiRequestIds.HEADER_NAME, requestId);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON.toJSONString(body));
        response.getWriter().flush();
    }

    private void logFailure(HttpServletRequest request, String errorCode, Throwable failure) {
        Throwable cause = failure.getCause();
        Throwable diagnostic = cause == null ? failure : cause;
        log.error("[openapi][{}] {} 请求失败: code={}, type={}, diagnosticType={}, stack={}",
                request.getMethod(), routePattern(request), errorCode, failure.getClass().getSimpleName(),
                diagnostic.getClass().getSimpleName(),
                Arrays.stream(diagnostic.getStackTrace()).limit(MAX_LOG_STACK_FRAMES).toList());
    }

    private String routePattern(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern instanceof String route ? route : "<unmatched>";
    }
}
