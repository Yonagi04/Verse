package com.yonagi.verse.modules.tenant.web;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.service.TenantInviteService;
import com.yonagi.verse.modules.tenant.web.dto.TenantInviteListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInviteReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInviteRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinInfoRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 租户邀请码创建、预览、列表与启停控制器。
 */
@RestController
@RequestMapping("/api/v1/tenants")
@RequiredArgsConstructor
public class TenantInviteController {

    private final TenantInviteService tenantInviteService;

    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/{tenantId}/invites")
    public Result<TenantInviteRespDTO> inviteUser(@CurrentUser Long userId,
                                                  @PathVariable Long tenantId,
                                                  @RequestBody TenantInviteReqDTO requestParam) {
        return Results.success(tenantInviteService.inviteUser(userId, tenantId, requestParam));
    }

    /**
     * 查询租户基本信息和邀请码（供前端 join 页面使用）。
     */
    @GetMapping("/invites/{inviteCode}/info")
    public Result<TenantJoinInfoRespDTO> getTenantAndInviteCodeInfo(@PathVariable String inviteCode) {
        if (inviteCode == null) {
            throw new ClientException(TenantErrorCodeEnum.INVITE_CODE_IS_NULL);
        }
        return Results.success(tenantInviteService.getTenantAndInviteCodeInfo(inviteCode));
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @GetMapping("/{tenantId}/invites")
    public Result<TenantInviteListRespDTO> listTenantInviteCodes(@CurrentUser Long userId,
                                                                 @PathVariable Long tenantId,
                                                                 @RequestParam @Valid Integer pageNum,
                                                                 @RequestParam @Valid Integer pageSize) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        PaginationPolicy.validate(pageNum, pageSize);
        return Results.success(tenantInviteService.listTenantInviteCodes(userId, tenantId, pageNum, pageSize));
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/{tenantId}/invites/{inviteCodeId}/deactivate")
    public Result<Boolean> deactivateInviteCode(@CurrentUser Long userId,
                                                @PathVariable Long tenantId,
                                                @PathVariable Long inviteCodeId) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        } else if (inviteCodeId == null) {
            throw new ClientException(TenantErrorCodeEnum.INVITE_CODE_IS_NULL);
        }
        return Results.success(tenantInviteService.deactivateInviteCode(userId, tenantId, inviteCodeId));
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/{tenantId}/invites/{inviteCodeId}/activate")
    public Result<Boolean> activateInviteCode(@CurrentUser Long userId,
                                              @PathVariable Long tenantId,
                                              @PathVariable Long inviteCodeId) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        } else if (inviteCodeId == null) {
            throw new ClientException(TenantErrorCodeEnum.INVITE_CODE_IS_NULL);
        }
        return Results.success(tenantInviteService.activateInviteCode(userId, tenantId, inviteCodeId));
    }
}
