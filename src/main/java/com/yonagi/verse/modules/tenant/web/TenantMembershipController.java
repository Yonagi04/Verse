package com.yonagi.verse.modules.tenant.web;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.service.TenantMembershipService;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantLeavePrepareRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantLeaveRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantMemberRoleUpdateReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantMembersListRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 租户成员加入、退出、列表及角色变更控制器。
 */
@RestController
@RequestMapping("/api/v1/tenants")
@RequiredArgsConstructor
public class TenantMembershipController {

    private final TenantMembershipService tenantMembershipService;

    @PostMapping("/join")
    public Result<TenantJoinRespDTO> joinTenant(@CurrentUser Long userId,
                                                @RequestBody @Valid TenantJoinReqDTO requestParam) {
        return Results.success(tenantMembershipService.joinTenant(userId, requestParam));
    }

    @PostMapping("/{tenantId}/leave/prepare")
    public Result<TenantLeavePrepareRespDTO> prepareLeaveTenant(@CurrentUser Long userId,
                                                                @PathVariable Long tenantId) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        return Results.success(tenantMembershipService.prepareLeaveTenant(userId, tenantId));
    }

    @PostMapping("/{tenantId}/leave/confirm")
    public Result<TenantLeaveRespDTO> leaveTenant(@CurrentUser Long userId, @PathVariable Long tenantId) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        return Results.success(tenantMembershipService.leaveTenant(userId, tenantId));
    }

    @GetMapping("/{tenantId}/members")
    public Result<TenantMembersListRespDTO> listTenantMembers(@CurrentUser Long userId,
                                                              @PathVariable Long tenantId,
                                                              @RequestParam @Valid Integer pageNum,
                                                              @RequestParam @Valid Integer pageSize) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        PaginationPolicy.validate(pageNum, pageSize);
        return Results.success(tenantMembershipService.listTenantMembers(userId, tenantId, pageNum, pageSize));
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/{tenantId}/members/{memberId}/role")
    public Result<Boolean> updateMemberRole(@CurrentUser Long userId,
                                            @PathVariable Long tenantId,
                                            @PathVariable Long memberId,
                                            @RequestBody @Valid TenantMemberRoleUpdateReqDTO requestParam) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        if (memberId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_ID_IS_NULL);
        }
        if (userId.equals(memberId)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_UPDATE_ID_SAME);
        }
        if (!RoleEnum.isValidRole(requestParam.getNewRole())) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_ROLE_ERROR);
        }
        return Results.success(tenantMembershipService.updateMemberRole(userId, tenantId, memberId, requestParam));
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @DeleteMapping("/{tenantId}/members/{memberId}/remove")
    public Result<Boolean> removeMember(@CurrentUser Long userId,
                                        @PathVariable Long tenantId,
                                        @PathVariable Long memberId) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        if (memberId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_ID_IS_NULL);
        }
        if (userId.equals(memberId)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_REMOVE_ID_SAME);
        }
        return Results.success(tenantMembershipService.removeMember(userId, tenantId, memberId));
    }
}
