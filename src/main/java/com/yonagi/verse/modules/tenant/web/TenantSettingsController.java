package com.yonagi.verse.modules.tenant.web;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.modules.tenant.service.TenantSettingsService;
import com.yonagi.verse.modules.tenant.api.TenantSettingsRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantSettingsUpdateReqDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 租户基础设置读写控制器。
 */
@RestController
@RequestMapping("/api/v1/tenants")
@RequiredArgsConstructor
public class TenantSettingsController {

    private final TenantSettingsService tenantSettingsService;

    @GetMapping("/{tenantId}/settings")
    public Result<TenantSettingsRespDTO> getTenantSettings(@CurrentUser Long userId,
                                                           @PathVariable Long tenantId) {
        return Results.success(tenantSettingsService.getSettings(userId, tenantId));
    }

    @PostMapping("/{tenantId}/settings/update")
    public Result<TenantSettingsRespDTO> updateTenantSettings(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestBody @Valid TenantSettingsUpdateReqDTO requestParam) {
        return Results.success(tenantSettingsService.updateSettings(userId, tenantId, requestParam));
    }
}
