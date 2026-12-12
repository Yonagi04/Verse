package com.yonagi.verse.modules.tenant.web;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.modules.tenant.service.TenantActivityQueryService;
import com.yonagi.verse.modules.tenant.web.dto.TenantActivityListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantActivityStatusRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 租户动态状态与分页流查询控制器。
 */
@RestController
@RequestMapping("/api/v1/tenants")
@RequiredArgsConstructor
public class TenantActivityController {

    private final TenantActivityQueryService tenantActivityQueryService;

    @GetMapping("/{tenantId}/activities/status")
    public Result<TenantActivityStatusRespDTO> getTenantActivityStatus(@CurrentUser Long userId,
                                                                       @PathVariable Long tenantId) {
        return Results.success(tenantActivityQueryService.getStatus(userId, tenantId));
    }

    @GetMapping("/{tenantId}/activities")
    public Result<TenantActivityListRespDTO> listTenantActivities(@CurrentUser Long userId,
                                                                  @PathVariable Long tenantId,
                                                                  @RequestParam(required = false) Integer limit,
                                                                  @RequestParam(required = false) String cursor) {
        return Results.success(tenantActivityQueryService.listActivities(userId, tenantId, limit, cursor));
    }
}
