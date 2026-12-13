package com.yonagi.verse.modules.tenant.web;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.modules.tenant.service.TenantPlanQueryService;
import com.yonagi.verse.modules.tenant.service.TenantPlanUpgradeService;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanUpgradeReqDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 租户方案查询与升级接口（强从属租户子资源）。
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/plan")
@RequiredArgsConstructor
public class TenantPlanController {

    private final TenantPlanQueryService planQueryService;
    private final TenantPlanUpgradeService planUpgradeService;

    /** 查询当前租户等级、实时配额水位、软超限诊断与三档目录。 */
    @GetMapping
    public Result<TenantPlanRespDTO> getPlan(@PathVariable Long tenantId) {
        return Results.success(planQueryService.getTenantPlan(UserContextHolder.get().getUserId(), tenantId));
    }

    /** 团队管理员在线升级当前租户方案。 */
    @PostMapping("/upgrade")
    public Result<TenantPlanRespDTO> upgradePlan(@PathVariable Long tenantId,
                                                 @Valid @RequestBody TenantPlanUpgradeReqDTO request) {
        return Results.success(planUpgradeService.upgradePlan(UserContextHolder.get().getUserId(), tenantId, request));
    }
}
