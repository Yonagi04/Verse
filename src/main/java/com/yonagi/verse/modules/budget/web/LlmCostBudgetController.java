package com.yonagi.verse.modules.budget.web;

import com.yonagi.verse.modules.budget.service.CostNotificationReadinessService;
import com.yonagi.verse.modules.budget.service.LlmCostBudgetConfigurationService;
import com.yonagi.verse.modules.budget.web.dto.CostNotificationReadinessRespDTO;
import com.yonagi.verse.modules.budget.web.dto.LlmCostBudgetUpdateReqDTO;
import com.yonagi.verse.modules.budget.web.dto.LlmCostStatusRespDTO;
import com.yonagi.verse.common.convention.result.*;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.util.List;

/** 当前租户的模型成本预算与告警就绪查询入口。 */
@RestController @RequiredArgsConstructor @RequestMapping("/api/v1/llm-services")
public class LlmCostBudgetController {
    private final LlmCostBudgetConfigurationService budgets;
    private final CostNotificationReadinessService readiness;
    @PostMapping("/{serviceId}/cost-budget/update") @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    public Result<LlmCostStatusRespDTO> updateBudget(@PathVariable Long serviceId,
                                                     @RequestBody @Valid LlmCostBudgetUpdateReqDTO request) {
        UserContext actor = UserContextHolder.get();
        return Results.success(budgets.update(actor.getUserId(),actor.getCurrentTenantId(),serviceId,request));
    }
    @GetMapping("/{serviceId}/cost-status")
    public Result<LlmCostStatusRespDTO> status(@PathVariable Long serviceId) {
        UserContext actor = UserContextHolder.get();
        return Results.success(budgets.status(actor.getUserId(),actor.getCurrentTenantId(),serviceId));
    }
    @GetMapping("/cost-status")
    public Result<LlmCostStatusRespDTO.Batch> statuses(@RequestParam List<Long> serviceIds) {
        UserContext actor = UserContextHolder.get();
        return Results.success(budgets.statuses(actor.getUserId(),actor.getCurrentTenantId(),serviceIds));
    }
    @GetMapping("/cost-notification-readiness") @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    public Result<CostNotificationReadinessRespDTO> readiness() {
        UserContext actor = UserContextHolder.get();
        return Results.success(readiness.readiness(actor.getUserId(),actor.getCurrentTenantId()));
    }
}
