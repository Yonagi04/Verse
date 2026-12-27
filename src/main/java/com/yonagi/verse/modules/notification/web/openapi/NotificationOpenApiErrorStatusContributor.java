package com.yonagi.verse.modules.notification.web.openapi;

import com.yonagi.verse.common.web.OpenApiErrorResolution;
import com.yonagi.verse.common.web.OpenApiErrorStatusContributor;
import com.yonagi.verse.modules.notification.domain.NotificationErrorCodeEnum;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * 站内通知域 OpenAPI 错误码到真实 HTTP 状态码的贡献者实现（5xx 显式指定安全枚举文案）。
 */
@Component
public class NotificationOpenApiErrorStatusContributor implements OpenApiErrorStatusContributor {

    private static final Map<String, OpenApiErrorResolution> RESOLUTIONS = Map.ofEntries(
            Map.entry(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND.code(),
                    OpenApiErrorResolution.of(HttpStatus.NOT_FOUND)),
            Map.entry(NotificationErrorCodeEnum.NOTIFICATION_READ_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            NotificationErrorCodeEnum.NOTIFICATION_READ_FAILED.code(),
                            NotificationErrorCodeEnum.NOTIFICATION_READ_FAILED.message())),
            Map.entry(NotificationErrorCodeEnum.NOTIFICATION_CREATE_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            NotificationErrorCodeEnum.NOTIFICATION_CREATE_FAILED.code(),
                            NotificationErrorCodeEnum.NOTIFICATION_CREATE_FAILED.message()))
    );

    @Override
    public Optional<OpenApiErrorResolution> resolve(String errorCode, String message) {
        if (errorCode == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(RESOLUTIONS.get(errorCode));
    }
}
