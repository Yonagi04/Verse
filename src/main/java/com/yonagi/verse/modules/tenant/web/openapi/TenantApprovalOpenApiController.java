package com.yonagi.verse.modules.tenant.web.openapi;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.common.web.OpenApiPageRespDTO;
import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.tenant.domain.TenantJoinRequestStatusEnum;
import com.yonagi.verse.modules.tenant.service.TenantApprovalService;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinRejectReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinReqListRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantJoinDecisionRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantJoinRejectReqDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantJoinRequestRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 开放平台租户加入申请审批控制器（接口 #14 ~ #16）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/tenants")
@RequiredArgsConstructor
public class TenantApprovalOpenApiController {

    private final TenantApprovalService tenantApprovalService;

    /** #14 分页查询指定团队租户的加入申请列表（仅管理员）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/join-requests")
    public Result<OpenApiPageRespDTO<OpenApiTenantJoinRequestRespDTO>> listJoinRequests(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "20") Integer size) {
        PaginationPolicy.validate(page, size);
        TenantJoinReqListRespDTO result = tenantApprovalService.listJoinRequests(userId, tenantId, page, size);
        List<OpenApiTenantJoinRequestRespDTO> items = result.getRequestList() == null
                ? List.of()
                : result.getRequestList().stream().map(this::toJoinRequest).toList();
        return Results.success(new OpenApiPageRespDTO<>(
                result.getPage(),
                result.getPageSize(),
                result.getTotal(),
                result.getTotalPages(),
                items));
    }

    /** #15 批准指定加入申请。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PostMapping("/{tenantId}/join-requests/{requestId}/approve")
    public Result<OpenApiTenantJoinDecisionRespDTO> approveJoinRequest(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long requestId) {
        tenantApprovalService.approveJoinRequest(userId, tenantId, requestId);
        return Results.success(new OpenApiTenantJoinDecisionRespDTO(
                String.valueOf(requestId),
                TenantJoinRequestStatusEnum.APPROVED.name()));
    }

    /** #16 拒绝指定加入申请（请求体可省略）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PostMapping("/{tenantId}/join-requests/{requestId}/reject")
    public Result<OpenApiTenantJoinDecisionRespDTO> rejectJoinRequest(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long requestId,
            @RequestBody(required = false) @Valid OpenApiTenantJoinRejectReqDTO requestParam) {
        TenantJoinRejectReqDTO command = new TenantJoinRejectReqDTO();
        if (requestParam != null) {
            command.setReviewComment(requestParam.getReviewComment());
        }
        tenantApprovalService.rejectJoinRequest(userId, tenantId, requestId, command);
        return Results.success(new OpenApiTenantJoinDecisionRespDTO(
                String.valueOf(requestId),
                TenantJoinRequestStatusEnum.REJECTED.name()));
    }

    private OpenApiTenantJoinRequestRespDTO toJoinRequest(TenantJoinReqListRespDTO.TenantJoinReqInfo src) {
        OpenApiTenantJoinRequestRespDTO dto = new OpenApiTenantJoinRequestRespDTO();
        dto.setRequestId(src.getRequestId() == null ? null : String.valueOf(src.getRequestId()));
        dto.setUserId(src.getUserId() == null ? null : String.valueOf(src.getUserId()));
        dto.setUsername(src.getUsername());
        dto.setInviteCode(src.getInviteCode());
        dto.setStatus(src.getStatus());
        dto.setReviewedBy(src.getReviewedBy());
        dto.setReviewComment(src.getReviewComment());
        dto.setRequestedAt(OpenApiTimestamps.format(src.getRequestedAt()));
        dto.setReviewedAt(OpenApiTimestamps.format(src.getReviewedAt()));
        return dto;
    }
}
