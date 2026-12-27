package com.yonagi.verse.modules.budget.web.openapi;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.modules.budget.service.CostNotificationReadinessService;
import com.yonagi.verse.modules.budget.service.TenantCostBudgetConfigurationService;
import com.yonagi.verse.modules.budget.web.dto.TenantCostStatusRespDTO;
import com.yonagi.verse.modules.budget.web.openapi.dto.OpenApiCostNotificationReadinessRespDTO;
import com.yonagi.verse.modules.budget.web.openapi.dto.OpenApiTenantCostBudgetPatchReqDTO;
import com.yonagi.verse.modules.budget.web.openapi.dto.OpenApiTenantCostStatusRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 开放平台租户级成本预算与预警控制器（第三阶段接口 #3 ~ #5；排除内部自动对账接口与字段）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/tenants")
@RequiredArgsConstructor
public class TenantBudgetOpenApiController {

    private final TenantCostBudgetConfigurationService budgetService;
    private final CostNotificationReadinessService readinessService;

    /** #3 查询指定租户的实时成本预算水位（管理员返回完整脱对账视图，成员返回脱敏摘要）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BUDGET_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/cost-status")
    public Result<OpenApiTenantCostStatusRespDTO> getCostStatus(@CurrentUser Long userId,
                                                                @PathVariable Long tenantId) {
        return Results.success(OpenApiTenantCostStatusRespDTO.from(
                budgetService.statusForOpenApi(userId, tenantId)));
    }

    /** #4 查询指定租户成本告警渠道配置就绪度（仅管理员）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BUDGET_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/cost-notification-readiness")
    public Result<OpenApiCostNotificationReadinessRespDTO> getNotificationReadiness(
            @CurrentUser Long userId,
            @PathVariable Long tenantId) {
        return Results.success(OpenApiCostNotificationReadinessRespDTO.from(
                readinessService.tenantReadiness(userId, tenantId)));
    }

    /** #5 局部更新指定租户成本预算与预警（仅管理员；开启/变更限额金额须显式传 acknowledgeImmediateLimit=true）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BUDGET_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PatchMapping("/{tenantId}/cost-budget")
    public Result<OpenApiTenantCostStatusRespDTO.Full> patchCostBudget(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestBody @Valid OpenApiTenantCostBudgetPatchReqDTO requestParam) {
        TenantCostStatusRespDTO.Full updated = budgetService.updateBudgetForOpenApi(
                userId,
                tenantId,
                requestParam.getExpectedVersion(),
                requestParam.getCostLimit() == null ? null : requestParam.getCostLimit().toDomainPatch(),
                requestParam.getCostWarning(),
                requestParam.getAcknowledgeImmediateLimit());
        return Results.success(OpenApiTenantCostStatusRespDTO.fromFull(updated));
    }
}
