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
import com.yonagi.verse.modules.tenant.service.TenantInviteService;
import com.yonagi.verse.modules.tenant.web.dto.TenantInviteListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInviteReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInviteRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantInviteCreateReqDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantInviteCreatedRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantInviteItemRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantInviteStatusRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Date;
import java.util.List;

/**
 * 开放平台租户邀请码管理控制器（接口 #10 ~ #13）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/tenants")
@RequiredArgsConstructor
public class TenantInviteOpenApiController {

    private final TenantInviteService tenantInviteService;

    /** #10 分页查询指定团队租户的邀请码列表（仅管理员）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/invites")
    public Result<OpenApiPageRespDTO<OpenApiTenantInviteItemRespDTO>> listInvites(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "20") Integer size) {
        PaginationPolicy.validate(page, size);
        TenantInviteListRespDTO result = tenantInviteService.listTenantInviteCodes(userId, tenantId, page, size);
        List<OpenApiTenantInviteItemRespDTO> items = result.getInviteCodes() == null
                ? List.of()
                : result.getInviteCodes().stream().map(this::toInviteItem).toList();
        return Results.success(new OpenApiPageRespDTO<>(
                result.getPage(),
                result.getPageSize(),
                result.getTotal(),
                result.getTotalPages(),
                items));
    }

    /** #11 为指定团队租户创建邀请码（请求体可省略，表示永久有效）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PostMapping("/{tenantId}/invites")
    public ResponseEntity<Result<OpenApiTenantInviteCreatedRespDTO>> createInvite(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestBody(required = false) @Valid OpenApiTenantInviteCreateReqDTO requestParam) {
        TenantInviteReqDTO command = new TenantInviteReqDTO();
        if (requestParam != null && requestParam.getExpiresAt() != null) {
            command.setExpireAt(Date.from(requestParam.getExpiresAt().toInstant()));
        }
        TenantInviteRespDTO created = tenantInviteService.inviteUser(userId, tenantId, command);
        OpenApiTenantInviteCreatedRespDTO resp = new OpenApiTenantInviteCreatedRespDTO();
        resp.setInviteId(created.getInviteId() == null ? null : String.valueOf(created.getInviteId()));
        resp.setInviteCode(created.getInviteCode());
        resp.setInviteUrl(created.getInviteUrl());
        resp.setExpiresAt(OpenApiTimestamps.format(created.getExpiresAt()));
        return ResponseEntity.status(HttpStatus.CREATED).body(Results.success(resp));
    }

    /** #12 停用指定邀请码。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PostMapping("/{tenantId}/invites/{inviteId}/deactivate")
    public Result<OpenApiTenantInviteStatusRespDTO> deactivateInvite(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long inviteId) {
        tenantInviteService.deactivateInviteCode(userId, tenantId, inviteId);
        return Results.success(new OpenApiTenantInviteStatusRespDTO(String.valueOf(inviteId), Boolean.FALSE));
    }

    /** #13 重新启用指定邀请码。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PostMapping("/{tenantId}/invites/{inviteId}/activate")
    public Result<OpenApiTenantInviteStatusRespDTO> activateInvite(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long inviteId) {
        tenantInviteService.activateInviteCode(userId, tenantId, inviteId);
        return Results.success(new OpenApiTenantInviteStatusRespDTO(String.valueOf(inviteId), Boolean.TRUE));
    }

    private OpenApiTenantInviteItemRespDTO toInviteItem(TenantInviteListRespDTO.TenantInviteInfo src) {
        OpenApiTenantInviteItemRespDTO dto = new OpenApiTenantInviteItemRespDTO();
        dto.setInviteId(src.getId() == null ? null : String.valueOf(src.getId()));
        dto.setCode(src.getCode());
        dto.setInviteUrl(src.getInviteUrl());
        dto.setCreatedBy(src.getCreatedBy() == null ? null : String.valueOf(src.getCreatedBy()));
        dto.setCreatedByUsername(src.getCreatedByUsername());
        dto.setUsageCount(src.getUsageCount());
        dto.setActive(Integer.valueOf(1).equals(src.getIsActive()));
        dto.setExpiresAt(OpenApiTimestamps.format(src.getExpiresAt()));
        dto.setCreatedAt(OpenApiTimestamps.format(src.getCreateTime()));
        return dto;
    }
}
