package com.yonagi.verse.modules.tenant.web;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.service.TenantApprovalService;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinRejectReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinReqListRespDTO;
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
 * 租户加入申请审批控制器。
 */
@RestController
@RequestMapping("/api/v1/tenants")
@RequiredArgsConstructor
public class TenantApprovalController {

    private final TenantApprovalService tenantApprovalService;

    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @GetMapping("/{tenantId}/join-requests")
    public Result<TenantJoinReqListRespDTO> listJoinRequests(@CurrentUser Long userId,
                                                             @PathVariable Long tenantId,
                                                             @RequestParam @Valid Integer pageNum,
                                                             @RequestParam Integer pageSize) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        PaginationPolicy.validate(pageNum, pageSize);
        return Results.success(tenantApprovalService.listJoinRequests(userId, tenantId, pageNum, pageSize));
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/{tenantId}/join-requests/{requestId}/approve")
    public Result<Boolean> approveJoinRequest(@CurrentUser Long userId,
                                              @PathVariable Long tenantId,
                                              @PathVariable Long requestId) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        } else if (requestId == null) {
            throw new ClientException(TenantErrorCodeEnum.REQUEST_ID_IS_NULL);
        }
        return Results.success(tenantApprovalService.approveJoinRequest(userId, tenantId, requestId));
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/{tenantId}/join-requests/{requestId}/reject")
    public Result<Boolean> rejectJoinRequest(@CurrentUser Long userId,
                                             @PathVariable Long tenantId,
                                             @PathVariable Long requestId,
                                             @RequestBody TenantJoinRejectReqDTO requestParam) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        } else if (requestId == null) {
            throw new ClientException(TenantErrorCodeEnum.REQUEST_ID_IS_NULL);
        }
        return Results.success(tenantApprovalService.rejectJoinRequest(userId, tenantId, requestId, requestParam));
    }

    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    @GetMapping("/{tenantId}/join-requests/unreviewed-count")
    public Result<Long> getUnreviewedJoinReqCount(@CurrentUser Long userId,
                                                  @PathVariable Long tenantId) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        return Results.success(tenantApprovalService.getUnreviewedJoinReqCount(userId, tenantId));
    }
}
