package com.yonagi.verse.modules.tenant.web.openapi;

import com.yonagi.verse.common.web.OpenApiErrorResolution;
import com.yonagi.verse.common.web.OpenApiErrorStatusContributor;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * 租户域 OpenAPI 错误码到真实 HTTP 状态码的贡献者实现。
 *
 * <p>同时落实防租户枚举策略：将 {@link TenantErrorCodeEnum#TENANT_NOT_EXIST} 与
 * {@link TenantErrorCodeEnum#TENANT_NOT_JOINED} 统一归一为 HTTP 404、统一错误码与统一脱敏文案，
 * 避免通过状态码、业务码或文案差异探测非本人租户的存在性与类型。</p>
 */
@Component
public class TenantOpenApiErrorStatusContributor implements OpenApiErrorStatusContributor {

    private static final String MASKED_TENANT_NOT_FOUND_MESSAGE = "目标租户不存在或无权访问";

    private static final OpenApiErrorResolution MASKED_TENANT_NOT_FOUND = OpenApiErrorResolution.of(
            HttpStatus.NOT_FOUND,
            TenantErrorCodeEnum.TENANT_NOT_EXIST.code(),
            MASKED_TENANT_NOT_FOUND_MESSAGE);

    private static final Map<String, OpenApiErrorResolution> RESOLUTIONS = Map.ofEntries(
            // 400 Bad Request
            Map.entry(TenantErrorCodeEnum.TENANT_ID_IS_NULL.code(), OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(TenantErrorCodeEnum.USER_ID_IS_NULL.code(), OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(TenantErrorCodeEnum.TENANT_MEMBER_ID_IS_NULL.code(), OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(TenantErrorCodeEnum.TENANT_MEMBER_ROLE_ERROR.code(), OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(TenantErrorCodeEnum.TENANT_APPROVAL_MODE_INVALID.code(), OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(TenantErrorCodeEnum.TENANT_MEMBER_UPDATE_ID_SAME.code(), OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(TenantErrorCodeEnum.TENANT_MEMBER_REMOVE_ID_SAME.code(), OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(TenantErrorCodeEnum.REQUEST_ID_IS_NULL.code(), OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(TenantErrorCodeEnum.REQUEST_APPROVE_SELF_ERROR.code(), OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(TenantErrorCodeEnum.INVITE_CODE_IS_NULL.code(), OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),

            // 403 Forbidden
            Map.entry(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_UPDATE.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_REMOVE.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantErrorCodeEnum.TENANT_CAN_NOT_LIST_MEMBERS.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantErrorCodeEnum.INVITE_CODE_CAN_NOT_GENE.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantErrorCodeEnum.TENANT_ACTIVITY_RECORDING_DISABLED.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantErrorCodeEnum.TENANT_COUNT_EXCEEDS.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantPlanErrorCodeEnum.PLAN_MEMBER_LIMIT_EXCEEDED.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantPlanErrorCodeEnum.PLAN_ADMIN_LIMIT_EXCEEDED.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantPlanErrorCodeEnum.PLAN_LLM_SERVICE_LIMIT_EXCEEDED.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantPlanErrorCodeEnum.PLAN_API_KEY_LIMIT_EXCEEDED.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantPlanErrorCodeEnum.PLAN_FREE_TEAM_LIMIT_EXCEEDED.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantPlanErrorCodeEnum.PLAN_USAGE_WINDOW_EXCEEDED.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),
            Map.entry(TenantPlanErrorCodeEnum.PLAN_EXPORT_NOT_ALLOWED.code(), OpenApiErrorResolution.of(HttpStatus.FORBIDDEN)),

            // 404 Not Found（防租户存在性与类型枚举）
            Map.entry(TenantErrorCodeEnum.TENANT_NOT_EXIST.code(), MASKED_TENANT_NOT_FOUND),
            Map.entry(TenantErrorCodeEnum.TENANT_NOT_JOINED.code(), MASKED_TENANT_NOT_FOUND),
            Map.entry(TenantErrorCodeEnum.TENANT_MEMBER_NOT_JOINED.code(), OpenApiErrorResolution.of(HttpStatus.NOT_FOUND)),
            Map.entry(TenantErrorCodeEnum.INVITE_CODE_NOT_FOUND.code(), OpenApiErrorResolution.of(HttpStatus.NOT_FOUND)),
            Map.entry(TenantErrorCodeEnum.REQUEST_NOT_FOUND.code(), OpenApiErrorResolution.of(HttpStatus.NOT_FOUND)),

            // 409 Conflict
            Map.entry(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH.code(), OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(TenantErrorCodeEnum.REQUEST_HAS_BEEN_REVIEWED.code(), OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(TenantErrorCodeEnum.INVITE_CODE_CAN_NOT_DEACTIVATE.code(), OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(TenantErrorCodeEnum.INVITE_CODE_CAN_NOT_ACTIVATE.code(), OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(TenantErrorCodeEnum.TENANT_INVITE_CODE_EXPIRED.code(), OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(TenantErrorCodeEnum.TENANT_HAS_BEEN_JOINED.code(), OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(UserErrorCodeEnum.USER_ACCOUNT_CLOSED.code(), OpenApiErrorResolution.of(HttpStatus.CONFLICT)),

            // 429 Too Many Requests
            Map.entry(TenantErrorCodeEnum.INVITE_CODE_GENE_PER_DAY_LIMIT.code(), OpenApiErrorResolution.of(HttpStatus.TOO_MANY_REQUESTS)),
            Map.entry(TenantErrorCodeEnum.TENANT_NOTIFICATION_SEND_PER_DAY_LIMIT.code(), OpenApiErrorResolution.of(HttpStatus.TOO_MANY_REQUESTS))
    );

    @Override
    public Optional<OpenApiErrorResolution> resolve(String errorCode, String message) {
        if (errorCode == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(RESOLUTIONS.get(errorCode));
    }
}
