package com.yonagi.verse.modules.budget.web.openapi;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.modules.budget.service.useralert.UserCostAlertQueryService;
import com.yonagi.verse.modules.budget.service.useralert.UserCostAlertSettingsService;
import com.yonagi.verse.modules.budget.web.dto.UserCostAlertSettingsReplaceReqDTO;
import com.yonagi.verse.modules.budget.web.openapi.dto.OpenApiUserCostAlertSettingsRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 开放平台本人费用预警设置与周期进度控制器（第三阶段接口 #10 ~ #11；租户受限密钥禁止访问）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/users/me/cost-alert")
@RequiredArgsConstructor
public class UserCostAlertOpenApiController {

    private final UserCostAlertQueryService queryService;
    private final UserCostAlertSettingsService settingsService;

    /** #10 查询本人日/周费用预警配置、当前周期累计进度与渠道就绪度。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BUDGET_READ, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
    @GetMapping
    public Result<OpenApiUserCostAlertSettingsRespDTO> getSettings(@CurrentUser Long userId) {
        return Results.success(OpenApiUserCostAlertSettingsRespDTO.from(queryService.getSettings(userId)));
    }

    /** #11 全量替换本人费用预警配置（PUT 语义，自带顶层 expectedVersion 乐观锁与同值幂等）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BUDGET_WRITE, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
    @PutMapping
    public Result<OpenApiUserCostAlertSettingsRespDTO> replaceSettings(
            @CurrentUser Long userId,
            @Valid @RequestBody UserCostAlertSettingsReplaceReqDTO requestParam) {
        return Results.success(OpenApiUserCostAlertSettingsRespDTO.from(
                settingsService.replace(userId, requestParam)));
    }
}
