package com.yonagi.verse.common.web;

import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.AbstractException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.OpenApiPaths;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Component;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/06/18 15:23
 */
@Component
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final int MAX_LOG_STACK_FRAMES = 12;

    private final OpenApiHttpStatusMapper openApiHttpStatusMapper;

    /** 兼容既有无参单元测试构造器。 */
    public GlobalExceptionHandler() {
        this(new OpenApiHttpStatusMapper(List.of()));
    }

    @Autowired
    public GlobalExceptionHandler(OpenApiHttpStatusMapper openApiHttpStatusMapper) {
        this.openApiHttpStatusMapper = openApiHttpStatusMapper == null
                ? new OpenApiHttpStatusMapper(List.of())
                : openApiHttpStatusMapper;
    }

    /** 精确金额解码失败仍返回管理接口业务错误，不能落入未知服务异常。 */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public Result<?> unreadable(org.springframework.http.converter.HttpMessageNotReadableException exception) {
        Throwable cause = exception;
        while (cause != null) {
            if (cause instanceof AbstractException business) return Results.failure(business);
            cause = cause.getCause();
        }
        return Results.failure(BaseErrorCode.CLIENT_ERROR.code(), "请求参数格式不正确");
    }
    /** 保留来源拒绝及限频的真实HTTP状态，供外部认证界面就地处理。 */
    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
    public org.springframework.http.ResponseEntity<Result<Void>> responseStatus(org.springframework.web.server.ResponseStatusException ex) {
        return org.springframework.http.ResponseEntity.status(ex.getStatusCode()).body(
                Results.failure(BaseErrorCode.CLIENT_ERROR.code(), ex.getReason()));
    }

    /** 返回首个字段校验提示，日志只记录校验错误数量。 */
    @ExceptionHandler(value = MethodArgumentNotValidException.class)
    public Result<Void> validExceptionHandler(HttpServletRequest request, MethodArgumentNotValidException ex) {
        BindingResult bindingResult = ex.getBindingResult();
        String exceptionMessage = Optional.ofNullable(bindingResult.getFieldError())
                .map(FieldError::getDefaultMessage)
                .orElse("");
        log.error("[{}] {} 参数校验失败: errorCount={}", request.getMethod(), routePattern(request),
                bindingResult.getErrorCount());
        return Results.failure(BaseErrorCode.CLIENT_ERROR.code(), exceptionMessage);
    }

    /** 保留领域错误响应，日志以错误码定位业务失败；对 OpenAPI 路径提供真实 HTTP 状态码纵深兜底。 */
    @ExceptionHandler(value = {AbstractException.class})
    public Result<Void> abstractException(HttpServletRequest request, AbstractException ex) {
        if (ex.getCause() != null) {
            logFailure(request, ex.getErrorCode(), ex);
        } else {
            log.error("[{}] {} 业务请求失败: code={}, type={}", request.getMethod(), routePattern(request),
                    ex.getErrorCode(), ex.getClass().getSimpleName());
        }
        if (OpenApiPaths.isOpenApiPath(request)) {
            OpenApiHttpStatusMapper.ResolvedError resolved = openApiHttpStatusMapper.resolve(ex);
            return writeOpenApiPreRoutingStatus(request, resolved);
        }
        return Results.failure(ex);
    }

    /**
     * 拦截认证异常
     */
    @ExceptionHandler(value = {AuthenticationException.class})
    public Result<Void> handleAuthenticationException(HttpServletRequest request, AuthenticationException ex) {
        log.warn("[{}] {} 认证失败: type={}", request.getMethod(), routePattern(request),
                ex.getClass().getSimpleName());
        return Results.failure(BaseErrorCode.TOKEN_INVALID.code(), "认证失败");
    }

    /**
     * 拦截权限不足异常
     */
    @ExceptionHandler(value = {AccessDeniedException.class})
    public Result<Void> handleAccessDeniedException(HttpServletRequest request, AccessDeniedException ex) {
        log.warn("[{}] {} 权限不足", request.getMethod(), routePattern(request));
        return Results.failure(BaseErrorCode.TOKEN_INVALID.code(), "权限不足");
    }

    /**
     * 拦截查询参数类型不匹配，例如 limit 不是有效整数。
     */
    @ExceptionHandler(value = MethodArgumentTypeMismatchException.class)
    public Result<Void> typeMismatchExceptionHandler(HttpServletRequest request,
                                                      MethodArgumentTypeMismatchException ex) {
        String message = "请求参数格式不正确";
        log.warn("[{}] {} [parameter] {}", request.getMethod(), routePattern(request), ex.getName());
        return Results.failure(BaseErrorCode.CLIENT_ERROR.code(), message);
    }

    /**
     * 拦截 multipart 文件大小超限异常。该异常发生在进入控制器之前，需要在此转换为统一响应。
     */
    @ExceptionHandler(value = {MaxUploadSizeExceededException.class})
    public Result<Void> handleMaxUploadSizeExceededException(HttpServletRequest request,
                                                              MaxUploadSizeExceededException ex) {
        log.warn("[{}] {} 图片大小超过上传上限: maxUploadSize={}",
                request.getMethod(), routePattern(request), ex.getMaxUploadSize());
        return Results.failure(BaseErrorCode.UPLOAD_FILE_SIZE_EXCEED.code(),
                BaseErrorCode.UPLOAD_FILE_SIZE_EXCEED.message());
    }

    /**
     * 拦截缺失必填 multipart 文件分片异常，归类为客户端错误而非未知系统异常。
     */
    @ExceptionHandler(value = {MissingServletRequestPartException.class})
    public Result<Void> handleMissingServletRequestPartException(HttpServletRequest request,
                                                                 MissingServletRequestPartException ex) {
        log.warn("[{}] {} 缺少上传文件分片: part={}",
                request.getMethod(), routePattern(request), ex.getRequestPartName());
        return Results.failure(BaseErrorCode.CLIENT_ERROR.code(), "缺少必填的上传文件参数");
    }

    /**
     * 拦截非超限的畸形 multipart 请求异常（如缺少 boundary 或非法 multipart 报文）。
     */
    @ExceptionHandler(value = {MultipartException.class})
    public Result<Void> handleMultipartException(HttpServletRequest request, MultipartException ex) {
        log.warn("[{}] {} 文件上传请求格式不正确: type={}",
                request.getMethod(), routePattern(request), ex.getClass().getSimpleName());
        return Results.failure(BaseErrorCode.CLIENT_ERROR.code(), "文件上传请求格式不正确");
    }

    /**
     * 拦截不支持的 Content-Type 协议错误，避免落入未知系统异常；OpenAPI 路径返回真实 415 与 requestId。
     */
    @ExceptionHandler(value = {HttpMediaTypeNotSupportedException.class})
    public Result<Void> handleHttpMediaTypeNotSupportedException(HttpServletRequest request,
                                                                 HttpMediaTypeNotSupportedException ex) {
        log.warn("[{}] {} 请求内容类型不支持: type={}",
                request.getMethod(), routePattern(request), ex.getClass().getSimpleName());
        if (OpenApiPaths.isOpenApiPath(request)) {
            OpenApiHttpStatusMapper.ResolvedError resolved =
                    openApiHttpStatusMapper.resolve(OpenApiGatewayErrorCode.OPENAPI_MEDIA_TYPE_NOT_SUPPORTED);
            return writeOpenApiPreRoutingStatus(request, resolved);
        }
        return Results.failure(BaseErrorCode.CLIENT_ERROR.code(), "请求内容类型不支持");
    }

    /** 拦截 OpenAPI 预路由 404（非 OpenAPI 路径保持既有全局兜底语义）。 */
    @ExceptionHandler(value = {NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Result<Void>> handleNotFound(HttpServletRequest request, Exception ex) {
        if (OpenApiPaths.isOpenApiPath(request)) {
            OpenApiHttpStatusMapper.ResolvedError resolved =
                    openApiHttpStatusMapper.resolve(OpenApiGatewayErrorCode.OPENAPI_ENDPOINT_NOT_FOUND);
            return buildOpenApiResponse(request, resolved);
        }
        logFailure(request, BaseErrorCode.SERVICE_ERROR.code(), ex);
        return ResponseEntity.ok(Results.failure());
    }

    /** 拦截 OpenAPI 预路由 405（非 OpenAPI 路径保持既有全局兜底语义）。 */
    @ExceptionHandler(value = {HttpRequestMethodNotSupportedException.class})
    public ResponseEntity<Result<Void>> handleMethodNotSupported(HttpServletRequest request,
                                                                 HttpRequestMethodNotSupportedException ex) {
        if (OpenApiPaths.isOpenApiPath(request)) {
            OpenApiHttpStatusMapper.ResolvedError resolved =
                    openApiHttpStatusMapper.resolve(OpenApiGatewayErrorCode.OPENAPI_METHOD_NOT_ALLOWED);
            return buildOpenApiResponse(request, resolved);
        }
        logFailure(request, BaseErrorCode.SERVICE_ERROR.code(), ex);
        return ResponseEntity.ok(Results.failure());
    }

    /** 拦截 OpenAPI 预路由 406（直接写出 JSON 绕过内容协商；非 OpenAPI 路径保持既有全局兜底语义）。 */
    @ExceptionHandler(value = {HttpMediaTypeNotAcceptableException.class})
    public ResponseEntity<Result<Void>> handleMediaTypeNotAcceptable(HttpServletRequest request,
                                                                     HttpServletResponse response,
                                                                     HttpMediaTypeNotAcceptableException ex) throws java.io.IOException {
        if (OpenApiPaths.isOpenApiPath(request)) {
            OpenApiHttpStatusMapper.ResolvedError resolved =
                    openApiHttpStatusMapper.resolve(OpenApiGatewayErrorCode.OPENAPI_MEDIA_TYPE_NOT_ACCEPTABLE);
            String requestId = OpenApiRequestIds.current(request);
            Result<Void> body = Results.failure(resolved.code(), resolved.message()).setRequestId(requestId);
            response.setStatus(resolved.status().value());
            response.setHeader(OpenApiRequestIds.HEADER_NAME, requestId);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write(JSON.toJSONString(body));
            response.getWriter().flush();
            return null;
        }
        logFailure(request, BaseErrorCode.SERVICE_ERROR.code(), ex);
        return ResponseEntity.ok(Results.failure());
    }

    /** 将可处理的未知异常转换为通用失败，致命错误继续传播。 */
    @ExceptionHandler(value = {Throwable.class})
    public Result<Void> throwableException(HttpServletRequest request, Throwable throwable) {
        FatalErrors.rethrowIfFatal(throwable);
        logFailure(request, BaseErrorCode.SERVICE_ERROR.code(), throwable);
        if (OpenApiPaths.isOpenApiPath(request)) {
            OpenApiHttpStatusMapper.ResolvedError resolved =
                    openApiHttpStatusMapper.resolve(BaseErrorCode.SERVICE_ERROR);
            return writeOpenApiPreRoutingStatus(request, resolved);
        }
        return Results.failure();
    }

    private ResponseEntity<Result<Void>> buildOpenApiResponse(HttpServletRequest request,
                                                              OpenApiHttpStatusMapper.ResolvedError resolved) {
        String requestId = OpenApiRequestIds.current(request);
        Result<Void> body = Results.failure(resolved.code(), resolved.message()).setRequestId(requestId);
        HttpHeaders headers = new HttpHeaders();
        headers.set(OpenApiRequestIds.HEADER_NAME, requestId);
        return ResponseEntity.status(resolved.status()).headers(headers).body(body);
    }

    private Result<Void> writeOpenApiPreRoutingStatus(HttpServletRequest request,
                                                      OpenApiHttpStatusMapper.ResolvedError resolved) {
        String requestId = OpenApiRequestIds.current(request);
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpServletResponse response = attrs.getResponse();
            if (response != null) {
                response.setStatus(resolved.status().value());
                response.setHeader(OpenApiRequestIds.HEADER_NAME, requestId);
            }
        }
        return Results.failure(resolved.code(), resolved.message()).setRequestId(requestId);
    }

    private void logFailure(HttpServletRequest request, String errorCode, Throwable failure) {
        Throwable cause = failure.getCause();
        Throwable diagnostic = cause == null ? failure : cause;
        // 异常消息可能回显请求值或依赖响应，只保留异常类型和有限的调用位置。
        log.error("[{}] {} 请求失败: code={}, type={}, diagnosticType={}, stack={}",
                request.getMethod(), routePattern(request), errorCode, failure.getClass().getSimpleName(),
                diagnostic.getClass().getSimpleName(),
                Arrays.stream(diagnostic.getStackTrace()).limit(MAX_LOG_STACK_FRAMES).toList());
    }

    private String routePattern(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern instanceof String route ? route : "<unmatched>";
    }
}
