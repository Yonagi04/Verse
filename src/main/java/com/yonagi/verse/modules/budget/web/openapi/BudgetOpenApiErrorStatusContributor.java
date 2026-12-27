package com.yonagi.verse.modules.budget.web.openapi;

import com.yonagi.verse.common.web.OpenApiErrorResolution;
import com.yonagi.verse.common.web.OpenApiErrorStatusContributor;
import com.yonagi.verse.modules.budget.domain.UserCostAlertErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * 预算域个人费用预警错误码（{@code A001601~A001603}）的 OpenAPI HTTP 状态码贡献者实现。
 *
 * <p>{@code CostBudgetErrorCodeEnum}（含 {@code A000612}）继续由 {@code ApiKeyOpenApiErrorStatusContributor}
 * 单一归口映射，两者无重叠。</p>
 */
@Component
public class BudgetOpenApiErrorStatusContributor implements OpenApiErrorStatusContributor {

    private static final Map<String, OpenApiErrorResolution> RESOLUTIONS = Map.ofEntries(
            Map.entry(UserCostAlertErrorCode.INVALID_SETTINGS.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST)),
            Map.entry(UserCostAlertErrorCode.VERSION_CONFLICT.code(),
                    OpenApiErrorResolution.of(HttpStatus.CONFLICT)),
            Map.entry(UserCostAlertErrorCode.CHANNEL_UNAVAILABLE.code(),
                    OpenApiErrorResolution.of(HttpStatus.BAD_REQUEST))
    );

    @Override
    public Optional<OpenApiErrorResolution> resolve(String errorCode, String message) {
        if (errorCode == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(RESOLUTIONS.get(errorCode));
    }
}
