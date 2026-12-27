package com.yonagi.verse.modules.apikey.web.openapi;

import com.yonagi.verse.common.web.OpenApiErrorResolution;
import com.yonagi.verse.common.web.OpenApiErrorStatusContributor;
import com.yonagi.verse.modules.apikey.api.ApiKeyErrorCodeEnum;
import com.yonagi.verse.modules.apikey.api.CostBudgetErrorCodeEnum;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * LLM API Key 及单 Key 成本预算域 OpenAPI 错误码到真实 HTTP 状态码的贡献者实现。
 *
 * <p>全部 5xx 映射均显式指定安全枚举文案作为 {@code overrideMessage}，防止底层异常信息外泄。</p>
 */
@Component
public class ApiKeyOpenApiErrorStatusContributor implements OpenApiErrorStatusContributor {

    private static final Map<String, OpenApiErrorResolution> RESOLUTIONS = Map.ofEntries(
            // 400 Bad Request
            Map.entry(ApiKeyErrorCodeEnum.API_KEY_EXPIRE_DATE_IS_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(ApiKeyErrorCodeEnum.API_KEY_ID_IS_NULL.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(ApiKeyErrorCodeEnum.API_KEY_EXPIRE_DATE_BEFORE_OLD_DATE.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(CostBudgetErrorCodeEnum.INVALID_CONFIG.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(CostBudgetErrorCodeEnum.NOT_READY.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(CostBudgetErrorCodeEnum.LLM_PRICE_REQUIRED.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(CostBudgetErrorCodeEnum.LLM_PRICE_DISABLE_REQUIRES_BUDGET_OFF.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(CostBudgetErrorCodeEnum.WARNING_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(CostBudgetErrorCodeEnum.CONFIRMATION_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),

            // 404 Not Found
            Map.entry(ApiKeyErrorCodeEnum.API_KEY_NOT_EXIST.code(),
                    OpenApiErrorResolution.of(HttpStatus.NOT_FOUND)),

            // 409 Conflict
            Map.entry(ApiKeyErrorCodeEnum.API_KEY_CAN_NOT_UPDATE.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(CostBudgetErrorCodeEnum.VERSION_CONFLICT.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(CostBudgetErrorCodeEnum.SETTINGS_VERSION_CONFLICT.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(CostBudgetErrorCodeEnum.BUDGET_CONFIRMATION_REQUIRED.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),

            // 429 Too Many Requests
            Map.entry(CostBudgetErrorCodeEnum.LIMIT_EXCEEDED.code(),
                    OpenApiErrorResolution.of(HttpStatus.TOO_MANY_REQUESTS)),

            // 500 Internal Server Error（显式安全脱敏文案）
            Map.entry(ApiKeyErrorCodeEnum.API_KEY_CREATE_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            ApiKeyErrorCodeEnum.API_KEY_CREATE_FAILED.code(),
                            ApiKeyErrorCodeEnum.API_KEY_CREATE_FAILED.message())),
            Map.entry(ApiKeyErrorCodeEnum.API_KEY_REVOKE_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            ApiKeyErrorCodeEnum.API_KEY_REVOKE_FAILED.code(),
                            ApiKeyErrorCodeEnum.API_KEY_REVOKE_FAILED.message())),
            Map.entry(ApiKeyErrorCodeEnum.API_KEY_UPDATE_ERROR.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            ApiKeyErrorCodeEnum.API_KEY_UPDATE_ERROR.code(),
                            ApiKeyErrorCodeEnum.API_KEY_UPDATE_ERROR.message())),

            // 503 Service Unavailable（显式安全脱敏文案）
            Map.entry(CostBudgetErrorCodeEnum.UNAVAILABLE.code(),
                    OpenApiErrorResolution.of(HttpStatus.SERVICE_UNAVAILABLE,
                            CostBudgetErrorCodeEnum.UNAVAILABLE.code(),
                            CostBudgetErrorCodeEnum.UNAVAILABLE.message()))
    );

    @Override
    public Optional<OpenApiErrorResolution> resolve(String errorCode, String message) {
        if (errorCode == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(RESOLUTIONS.get(errorCode));
    }
}
