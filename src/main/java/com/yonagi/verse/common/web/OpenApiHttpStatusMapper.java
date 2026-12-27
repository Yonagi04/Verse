package com.yonagi.verse.common.web;

import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.errorcode.IErrorCode;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.AbstractException;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * OpenAPI 真实 HTTP 状态码与对外脱敏错误契约映射器。
 *
 * <p>仅内置 {@code common} 通用/网关错误码映射，各业务模块领域错误码通过
 * {@link OpenApiErrorStatusContributor} SPI 注入，避免 {@code common} 反向依赖业务模块。</p>
 */
@Component
public class OpenApiHttpStatusMapper {

    private static final String DEFAULT_SERVER_MESSAGE = BaseErrorCode.SERVICE_ERROR.message();

    private static final Map<String, HttpStatus> BUILTIN_STATUS_MAP = Map.ofEntries(
            Map.entry(BaseErrorCode.CLIENT_ERROR.code(), HttpStatus.BAD_REQUEST),
            Map.entry(BaseErrorCode.UPLOAD_FILE_SIZE_EXCEED.code(), HttpStatus.PAYLOAD_TOO_LARGE),
            Map.entry(BaseErrorCode.TOKEN_INVALID.code(), HttpStatus.UNAUTHORIZED),
            Map.entry(BaseErrorCode.TOKEN_EXPIRED.code(), HttpStatus.UNAUTHORIZED),
            Map.entry(BaseErrorCode.TOKEN_MISSING.code(), HttpStatus.UNAUTHORIZED),
            Map.entry(BaseErrorCode.API_KEY_INVALID.code(), HttpStatus.UNAUTHORIZED),
            Map.entry(BaseErrorCode.SERVICE_TIMEOUT_ERROR.code(), HttpStatus.GATEWAY_TIMEOUT),
            Map.entry(BaseErrorCode.SERVICE_ERROR.code(), HttpStatus.INTERNAL_SERVER_ERROR),
            Map.entry(BaseErrorCode.REMOTE_ERROR.code(), HttpStatus.BAD_GATEWAY),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_KEY_MISSING.code(), HttpStatus.UNAUTHORIZED),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code(), HttpStatus.UNAUTHORIZED),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_KEY_EXPIRED.code(), HttpStatus.UNAUTHORIZED),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_RATE_LIMITED.code(), HttpStatus.TOO_MANY_REQUESTS),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_ENDPOINT_NOT_FOUND.code(), HttpStatus.NOT_FOUND),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_METHOD_NOT_ALLOWED.code(), HttpStatus.METHOD_NOT_ALLOWED),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_MEDIA_TYPE_NOT_SUPPORTED.code(), HttpStatus.UNSUPPORTED_MEDIA_TYPE),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_MEDIA_TYPE_NOT_ACCEPTABLE.code(), HttpStatus.NOT_ACCEPTABLE),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_SCOPE_INSUFFICIENT.code(), HttpStatus.FORBIDDEN),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_TENANT_NOT_ALLOWED.code(), HttpStatus.FORBIDDEN),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE.code(), HttpStatus.SERVICE_UNAVAILABLE),
            Map.entry(OpenApiGatewayErrorCode.OPENAPI_DISABLED.code(), HttpStatus.SERVICE_UNAVAILABLE)
    );

    private final List<OpenApiErrorStatusContributor> contributors;

    @Autowired
    public OpenApiHttpStatusMapper(List<OpenApiErrorStatusContributor> contributors) {
        this.contributors = contributors == null ? List.of() : List.copyOf(contributors);
    }

    /**
     * 将业务异常映射为对外安全的 HTTP 状态码、稳定错误码与展示文案。
     *
     * @param exception 业务或服务端异常
     * @return 解析后的完整错误响应描述
     */
    public ResolvedError resolve(AbstractException exception) {
        String rawCode = exception.getErrorCode() != null
                ? exception.getErrorCode()
                : BaseErrorCode.SERVICE_ERROR.code();
        String rawMessage = exception.getErrorMessage() != null
                ? exception.getErrorMessage()
                : DEFAULT_SERVER_MESSAGE;

        HttpStatus builtin = BUILTIN_STATUS_MAP.get(rawCode);
        if (builtin != null) {
            String message = builtin.is5xxServerError() && exception instanceof ServerException
                    ? sanitizeServerMessage(rawCode, rawMessage)
                    : rawMessage;
            return new ResolvedError(builtin, rawCode, message);
        }

        for (OpenApiErrorStatusContributor contributor : contributors) {
            if (contributor == null) {
                continue;
            }
            Optional<OpenApiErrorResolution> contributed = contributor.resolve(rawCode, rawMessage);
            if (contributed.isPresent()) {
                OpenApiErrorResolution resolution = contributed.get();
                String code = resolution.overrideCode() != null ? resolution.overrideCode() : rawCode;
                String message = resolution.overrideMessage() != null ? resolution.overrideMessage() : rawMessage;
                return new ResolvedError(resolution.status(), code, message);
            }
        }

        if (exception instanceof ClientException) {
            return new ResolvedError(HttpStatus.BAD_REQUEST, rawCode, rawMessage);
        }
        return new ResolvedError(HttpStatus.INTERNAL_SERVER_ERROR, rawCode, DEFAULT_SERVER_MESSAGE);
    }

    /**
     * 直接由已知网关错误码构造解析结果。
     *
     * @param errorCode 网关错误码
     * @return 解析后的完整错误响应描述
     */
    public ResolvedError resolve(IErrorCode errorCode) {
        HttpStatus status = BUILTIN_STATUS_MAP.getOrDefault(errorCode.code(), HttpStatus.INTERNAL_SERVER_ERROR);
        return new ResolvedError(status, errorCode.code(), errorCode.message());
    }

    private String sanitizeServerMessage(String code, String rawMessage) {
        if (OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE.code().equals(code)
                || OpenApiGatewayErrorCode.OPENAPI_DISABLED.code().equals(code)) {
            return rawMessage;
        }
        return DEFAULT_SERVER_MESSAGE;
    }

    /** 最终用于构建 HTTP 错误响应的不可变结果。 */
    public record ResolvedError(
            /** 真实 HTTP 状态码。 */ HttpStatus status,
            /** 对外返回错误码。 */ String code,
            /** 对外返回安全提示文案。 */ String message) {
    }
}
