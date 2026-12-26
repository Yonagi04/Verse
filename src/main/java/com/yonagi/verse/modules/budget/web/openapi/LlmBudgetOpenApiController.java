package com.yonagi.verse.modules.budget.web.openapi;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.modules.budget.service.CostNotificationReadinessService;
import com.yonagi.verse.modules.budget.service.LlmCostBudgetConfigurationService;
import com.yonagi.verse.modules.budget.web.dto.LlmCostStatusRespDTO;
import com.yonagi.verse.modules.budget.web.openapi.dto.OpenApiCostNotificationReadinessRespDTO;
import com.yonagi.verse.modules.budget.web.openapi.dto.OpenApiLlmCostBudgetPatchReqDTO;
import com.yonagi.verse.modules.budget.web.openapi.dto.OpenApiLlmCostStatusRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 开放平台模型级成本预算与预警控制器（第三阶段接口 #6 ~ #9）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/tenants")
@RequiredArgsConstructor
public class LlmBudgetOpenApiController {

    private final LlmCostBudgetConfigurationService budgetService;
    private final CostNotificationReadinessService readinessService;

    /** #6 查询指定模型服务的实时成本预算水位（管理员完整视图，成员脱敏摘要）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BUDGET_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/llm-services/{serviceId}/cost-status")
    public Result<OpenApiLlmCostStatusRespDTO> getServiceCostStatus(@CurrentUser Long userId,
                                                                    @PathVariable Long tenantId,
                                                                    @PathVariable Long serviceId) {
        return Results.success(OpenApiLlmCostStatusRespDTO.from(
                budgetService.status(userId, tenantId, serviceId)));
    }

    /** #7 批量查询指定租户下多个模型服务的实时成本水位（单次上限 100 个）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BUDGET_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/llm-services/cost-status")
    public Result<OpenApiLlmCostStatusRespDTO.Batch> getServiceCostStatuses(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestParam List<Long> serviceIds) {
        return Results.success(OpenApiLlmCostStatusRespDTO.fromBatch(
                budgetService.statuses(userId, tenantId, serviceIds)));
    }

    /** #8 局部更新指定模型服务的成本限额与预警配置（仅管理员；支持仅改预警与同值幂等）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BUDGET_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PatchMapping("/{tenantId}/llm-services/{serviceId}/cost-budget")
    public Result<OpenApiLlmCostStatusRespDTO> patchServiceCostBudget(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long serviceId,
            @RequestBody @Valid OpenApiLlmCostBudgetPatchReqDTO requestParam) {
        LlmCostStatusRespDTO updated = budgetService.updateForOpenApi(
                userId,
                tenantId,
                serviceId,
                requestParam.getExpectedVersion(),
                requestParam.getCostLimit() == null ? null : requestParam.getCostLimit().toDomainPatch(),
                requestParam.getCostWarning());
        return Results.success(OpenApiLlmCostStatusRespDTO.from(updated));
    }

    /** #9 查询指定租户模型级成本告警渠道配置就绪度（仅管理员）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BUDGET_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/llm-services/cost-notification-readiness")
    public Result<OpenApiCostNotificationReadinessRespDTO> getNotificationReadiness(
            @CurrentUser Long userId,
            @PathVariable Long tenantId) {
        return Results.success(OpenApiCostNotificationReadinessRespDTO.from(
                readinessService.readiness(userId, tenantId)));
    }
}
