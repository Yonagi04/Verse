package com.yonagi.verse.modules.billing.web.openapi;

import com.yonagi.verse.common.web.OpenApiErrorResolution;
import com.yonagi.verse.common.web.OpenApiErrorStatusContributor;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * 支付计费只读对账域 OpenAPI 错误码到真实 HTTP 状态码的贡献者实现。
 */
@Component
public class BillingOpenApiErrorStatusContributor implements OpenApiErrorStatusContributor {

    private static final Map<String, OpenApiErrorResolution> RESOLUTIONS = Map.ofEntries(
            Map.entry(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(BillingErrorCodeEnum.BILLING_DISABLED.code(),
                    OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND.code(),
                    OpenApiErrorResolution.of(HttpStatus.NOT_FOUND)),
            Map.entry(BillingErrorCodeEnum.BILLING_SUBSCRIPTION_NOT_FOUND.code(),
                    OpenApiErrorResolution.of(HttpStatus.NOT_FOUND)),
            Map.entry(BillingErrorCodeEnum.BILLING_RATE_LIMITED.code(),
                    OpenApiErrorResolution.of(HttpStatus.TOO_MANY_REQUESTS)),
            Map.entry(BillingErrorCodeEnum.BILLING_PROVIDER_UNAVAILABLE.code(),
                    OpenApiErrorResolution.of(HttpStatus.SERVICE_UNAVAILABLE,
                            BillingErrorCodeEnum.BILLING_PROVIDER_UNAVAILABLE.code(),
                            BillingErrorCodeEnum.BILLING_PROVIDER_UNAVAILABLE.message())),
            Map.entry(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_GATEWAY,
                            BillingErrorCodeEnum.BILLING_GATEWAY_ERROR.code(),
                            BillingErrorCodeEnum.BILLING_GATEWAY_ERROR.message())),
            Map.entry(BillingErrorCodeEnum.BILLING_SYNC_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_GATEWAY,
                            BillingErrorCodeEnum.BILLING_SYNC_FAILED.code(),
                            BillingErrorCodeEnum.BILLING_SYNC_FAILED.message()))
    );

    @Override
    public Optional<OpenApiErrorResolution> resolve(String errorCode, String message) {
        if (errorCode == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(RESOLUTIONS.get(errorCode));
    }
}
