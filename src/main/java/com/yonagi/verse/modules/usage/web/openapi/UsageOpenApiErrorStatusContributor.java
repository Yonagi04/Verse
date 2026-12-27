package com.yonagi.verse.modules.usage.web.openapi;

import com.yonagi.verse.common.web.OpenApiErrorResolution;
import com.yonagi.verse.common.web.OpenApiErrorStatusContributor;
import com.yonagi.verse.modules.usage.api.UsageReportingErrorCodeEnum;
import com.yonagi.verse.modules.usage.domain.UserModelActivityCalendarErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * 用量统计域 OpenAPI 错误码到真实 HTTP 状态码的贡献者实现。
 *
 * <p>5xx 错误码显式指定安全枚举文案作为 {@code overrideMessage}，避免底层异常细节泄露。</p>
 */
@Component
public class UsageOpenApiErrorStatusContributor implements OpenApiErrorStatusContributor {

    private static final Map<String, OpenApiErrorResolution> RESOLUTIONS = Map.ofEntries(
            // 400 Bad Request
            Map.entry(UsageReportingErrorCodeEnum.GRANULARITY_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(UsageReportingErrorCodeEnum.RANGE_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(UsageReportingErrorCodeEnum.FILTER_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(UsageReportingErrorCodeEnum.DIMENSION_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(UsageReportingErrorCodeEnum.EXPORT_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(UserModelActivityCalendarErrorCode.INVALID_RANGE.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),

            // 403 Forbidden
            Map.entry(UsageReportingErrorCodeEnum.PERMISSION_DENIED.code(),
                    OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),

            // 429 Too Many Requests
            Map.entry(UsageReportingErrorCodeEnum.EXPORT_TOO_LARGE.code(),
                    OpenApiErrorResolution.of(HttpStatus.TOO_MANY_REQUESTS)),
            Map.entry(UsageReportingErrorCodeEnum.EXPORT_BUSY.code(),
                    OpenApiErrorResolution.of(HttpStatus.TOO_MANY_REQUESTS)),

            // 500 Internal Server Error（显式安全脱敏文案）
            Map.entry(UsageReportingErrorCodeEnum.EXPORT_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            UsageReportingErrorCodeEnum.EXPORT_FAILED.code(),
                            UsageReportingErrorCodeEnum.EXPORT_FAILED.message()))
    );

    @Override
    public Optional<OpenApiErrorResolution> resolve(String errorCode, String message) {
        if (errorCode == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(RESOLUTIONS.get(errorCode));
    }
}
