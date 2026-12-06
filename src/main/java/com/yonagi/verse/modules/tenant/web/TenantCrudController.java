package com.yonagi.verse.modules.tenant.web;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.TenantContextExempt;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.service.TenantCrudService;
import com.yonagi.verse.modules.tenant.web.dto.TenantClosePrepareRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantCloseReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantCreateReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantSendNotificationReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantSwitchRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantUpdateReqDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 租户核心生命周期、切换与租户内公告控制器。
 */
@RestController
@RequestMapping("/api/v1/tenants")
@RequiredArgsConstructor
public class TenantCrudController {

    private final TenantCrudService tenantCrudService;

    @GetMapping
    public Result<List<TenantInfoListRespDTO>> listTenants(@CurrentUser Long userId) {
        return Results.success(tenantCrudService.listTenants(userId));
    }

    @PostMapping("/create")
    public Result<Boolean> createTenant(@CurrentUser Long userId,
                                        @RequestBody @Valid TenantCreateReqDTO requestParam) {
        return Results.success(tenantCrudService.createTenant(userId, requestParam));
    }

    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    @PostMapping("/{tenantId}/update")
    public Result<Boolean> updateTenant(@CurrentUser Long userId,
                                        @PathVariable Long tenantId,
                                        @RequestBody @Valid TenantUpdateReqDTO requestParam) {
        return Results.success(tenantCrudService.updateTenant(userId, tenantId, requestParam));
    }

    @GetMapping("/{tenantId}/info")
    @TenantContextExempt(reason = "已加入租户的详情查看不改变当前租户，成员身份由服务层校验")
    public Result<TenantInfoRespDTO> getTenantInfo(@CurrentUser Long userId,
                                                   @PathVariable Long tenantId) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        return Results.success(tenantCrudService.getTenantInfo(userId, tenantId));
    }

    @PreAuthorize("hasAnyRole('SUPER_ADMIN')")
    @PostMapping("/{tenantId}/disable/prepare")
    public Result<TenantClosePrepareRespDTO> prePareCloseTenant(@CurrentUser Long userId,
                                                                @PathVariable Long tenantId) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        return Results.success(tenantCrudService.prepareCloseTenant(userId, tenantId));
    }

    @PreAuthorize("hasAnyRole('SUPER_ADMIN')")
    @PostMapping("/{tenantId}/disable/confirm")
    public Result<Boolean> closeTenant(@CurrentUser Long userId,
                                       @PathVariable Long tenantId,
                                       @RequestBody @Valid TenantCloseReqDTO requestParam) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        return Results.success(tenantCrudService.closeTenant(userId, tenantId, requestParam));
    }

    @PostMapping("/{tenantId}/switch")
    @TenantContextExempt(reason = "切换目标租户天然允许不同于当前活跃租户")
    public Result<TenantSwitchRespDTO> switchTenant(@CurrentUser Long userId,
                                                    @PathVariable Long tenantId) {
        return Results.success(tenantCrudService.switchTenant(userId, tenantId));
    }

    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    @PostMapping("/{tenantId}/notifications/send")
    public Result<Boolean> sendNotificationInTenant(@CurrentUser Long userId,
                                                    @PathVariable Long tenantId,
                                                    @RequestBody @Valid TenantSendNotificationReqDTO requestParam) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        return Results.success(tenantCrudService.sendNotificationInTenant(userId, tenantId, requestParam));
    }
}
