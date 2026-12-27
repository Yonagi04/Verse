package com.yonagi.verse.modules.llm.web.openapi;

import com.yonagi.verse.common.web.OpenApiErrorResolution;
import com.yonagi.verse.common.web.OpenApiErrorStatusContributor;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.domain.LlmAuditErrorCodeEnum;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * LLM 服务管理与调用审计域 OpenAPI 错误码到真实 HTTP 状态码的贡献者实现。
 *
 * <p>全部 5xx 映射均显式指定安全枚举文案作为 {@code overrideMessage}，防止上游或存储异常细节外泄。</p>
 */
@Component
public class LlmOpenApiErrorStatusContributor implements OpenApiErrorStatusContributor {

    private static final Map<String, OpenApiErrorResolution> RESOLUTIONS = Map.ofEntries(
            // 400 Bad Request
            Map.entry(LlmManageErrorCodeEnum.LLM_SERVICE_ID_IS_NULL.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.PAGINATION_PARAM_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_UPDATE_PARAM_EMPTY.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_FALLBACK_ID_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_FALLBACK_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_TAG_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_TOKEN_LIMIT_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_PRICING_INCOMPLETE.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_PRICE_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_PEAK_PERIOD_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_CAPABILITY_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_NAME_RESERVED.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(LlmAuditErrorCodeEnum.AUDIT_PAGINATION_PARAM_INVALID.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),

            // 404 Not Found
            Map.entry(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST.code(),
                    OpenApiErrorResolution.of(HttpStatus.NOT_FOUND)),
            Map.entry(LlmAuditErrorCodeEnum.AUDIT_LOG_NOT_FOUND.code(),
                    OpenApiErrorResolution.of(HttpStatus.NOT_FOUND)),
            Map.entry(LlmAuditErrorCodeEnum.AUDIT_CONTENT_UNAVAILABLE.code(),
                    OpenApiErrorResolution.of(HttpStatus.NOT_FOUND)),

            // 409 Conflict
            Map.entry(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(LlmManageErrorCodeEnum.LLM_CAN_NOT_UPDATE.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(LlmManageErrorCodeEnum.LLM_HAS_BEEN_DISABLED.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(LlmManageErrorCodeEnum.LLM_HAS_BEEN_ENABLED.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(LlmManageErrorCodeEnum.LLM_REMOVE_TOKEN_EXPIRED.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(LlmManageErrorCodeEnum.LLM_ROUTING_POLICY_VERSION_CONFLICT.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),

            // 500 Internal Server Error（显式安全脱敏文案）
            Map.entry(LlmManageErrorCodeEnum.LLM_ADD_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            LlmManageErrorCodeEnum.LLM_ADD_FAILED.code(),
                            LlmManageErrorCodeEnum.LLM_ADD_FAILED.message())),
            Map.entry(LlmManageErrorCodeEnum.LLM_UPDATE_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            LlmManageErrorCodeEnum.LLM_UPDATE_FAILED.code(),
                            LlmManageErrorCodeEnum.LLM_UPDATE_FAILED.message())),
            Map.entry(LlmManageErrorCodeEnum.LLM_DISABLE_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            LlmManageErrorCodeEnum.LLM_DISABLE_FAILED.code(),
                            LlmManageErrorCodeEnum.LLM_DISABLE_FAILED.message())),
            Map.entry(LlmManageErrorCodeEnum.LLM_ENABLE_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            LlmManageErrorCodeEnum.LLM_ENABLE_FAILED.code(),
                            LlmManageErrorCodeEnum.LLM_ENABLE_FAILED.message())),
            Map.entry(LlmManageErrorCodeEnum.LLM_REMOVE_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            LlmManageErrorCodeEnum.LLM_REMOVE_FAILED.code(),
                            LlmManageErrorCodeEnum.LLM_REMOVE_FAILED.message())),
            Map.entry(LlmManageErrorCodeEnum.THREAD_INTERRUPTED.code(),
                    OpenApiErrorResolution.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            LlmManageErrorCodeEnum.THREAD_INTERRUPTED.code(),
                            LlmManageErrorCodeEnum.THREAD_INTERRUPTED.message())),

            // 503 Service Unavailable（显式安全脱敏文案）
            Map.entry(LlmAuditErrorCodeEnum.AUDIT_S3_READ_FAILED.code(),
                    OpenApiErrorResolution.of(HttpStatus.SERVICE_UNAVAILABLE,
                            LlmAuditErrorCodeEnum.AUDIT_S3_READ_FAILED.code(),
                            LlmAuditErrorCodeEnum.AUDIT_S3_READ_FAILED.message()))
    );

    @Override
    public Optional<OpenApiErrorResolution> resolve(String errorCode, String message) {
        if (errorCode == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(RESOLUTIONS.get(errorCode));
    }
}
