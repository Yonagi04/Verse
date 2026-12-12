package com.yonagi.verse.modules.budget.web;

import com.yonagi.verse.modules.budget.service.CostNotificationReadinessService;
import com.yonagi.verse.modules.budget.service.TenantCostBudgetConfigurationService;
import com.yonagi.verse.modules.budget.web.dto.CostNotificationReadinessRespDTO;
import com.yonagi.verse.modules.budget.web.dto.TenantCostStatusRespDTO;
import com.yonagi.verse.modules.budget.web.dto.TenantSettingsSaveRespDTO;
import com.yonagi.verse.common.convention.result.*;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.modules.budget.web.dto.TenantSettingsSaveReqDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController @RequiredArgsConstructor @RequestMapping("/api/v1/tenants/{tenantId}")
public class TenantCostBudgetController {
    private final TenantCostBudgetConfigurationService budgets;
    private final CostNotificationReadinessService readiness;
    @PostMapping("/settings/save")
    public Result<TenantSettingsSaveRespDTO> save(@PathVariable Long tenantId,
                                                @Valid @RequestBody TenantSettingsSaveReqDTO request) {
        return Results.success(budgets.save(UserContextHolder.get().getUserId(), tenantId, request));
    }
    @GetMapping("/cost-status")
    public Result<TenantCostStatusRespDTO> status(@PathVariable Long tenantId) {
        return Results.success(budgets.status(UserContextHolder.get().getUserId(), tenantId));
    }
    @GetMapping("/cost-notification-readiness")
    public Result<CostNotificationReadinessRespDTO> readiness(@PathVariable Long tenantId) {
        return Results.success(readiness.tenantReadiness(UserContextHolder.get().getUserId(), tenantId));
    }
}
