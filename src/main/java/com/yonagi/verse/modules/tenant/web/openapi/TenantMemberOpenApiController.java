package com.yonagi.verse.modules.tenant.web.openapi;

import com.yonagi.verse.common.convention.exception.ClientException;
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
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.service.TenantMembershipService;
import com.yonagi.verse.modules.tenant.web.dto.TenantMemberRoleUpdateReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantMembersListRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantMemberRemovedRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantMemberRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantMemberRoleReqDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantMemberRoleRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 开放平台租户成员治理控制器（接口 #7 ~ #9）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/tenants")
@RequiredArgsConstructor
public class TenantMemberOpenApiController {

    private final TenantMembershipService tenantMembershipService;

    /** #7 分页查询指定团队租户下的有效成员列表。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/members")
    public Result<OpenApiPageRespDTO<OpenApiTenantMemberRespDTO>> listMembers(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "20") Integer size) {
        PaginationPolicy.validate(page, size);
        TenantMembersListRespDTO result = tenantMembershipService.listTenantMembers(userId, tenantId, page, size);
        List<OpenApiTenantMemberRespDTO> items = result.getTenantMembers() == null
                ? List.of()
                : result.getTenantMembers().stream().map(this::toMember).toList();
        return Results.success(new OpenApiPageRespDTO<>(
                result.getPage(),
                result.getPageSize(),
                result.getTotal(),
                result.getTotalPages(),
                items));
    }

    /** #8 变更指定成员在团队租户中的角色（ADMIN / MEMBER）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PatchMapping("/{tenantId}/members/{memberId}/role")
    public Result<OpenApiTenantMemberRoleRespDTO> updateMemberRole(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long memberId,
            @RequestBody @Valid OpenApiTenantMemberRoleReqDTO requestParam) {
        if (userId.equals(memberId)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_UPDATE_ID_SAME);
        }
        TenantMemberRoleUpdateReqDTO command = new TenantMemberRoleUpdateReqDTO();
        command.setNewRole(requestParam.getRole());
        tenantMembershipService.updateMemberRole(userId, tenantId, memberId, command);
        return Results.success(new OpenApiTenantMemberRoleRespDTO(
                String.valueOf(tenantId),
                String.valueOf(memberId),
                requestParam.getRole()));
    }

    /** #9 将指定成员移出团队租户。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @DeleteMapping("/{tenantId}/members/{memberId}")
    public Result<OpenApiTenantMemberRemovedRespDTO> removeMember(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long memberId) {
        if (userId.equals(memberId)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_REMOVE_ID_SAME);
        }
        tenantMembershipService.removeMember(userId, tenantId, memberId);
        return Results.success(new OpenApiTenantMemberRemovedRespDTO(
                Boolean.TRUE,
                String.valueOf(tenantId),
                String.valueOf(memberId)));
    }

    private OpenApiTenantMemberRespDTO toMember(TenantMembersListRespDTO.TenantMemberInfo src) {
        OpenApiTenantMemberRespDTO dto = new OpenApiTenantMemberRespDTO();
        dto.setUserId(src.getUserId() == null ? null : String.valueOf(src.getUserId()));
        dto.setUsername(src.getUsername());
        dto.setNickname(src.getNickname());
        dto.setRole(src.getRole());
        dto.setJoinedAt(OpenApiTimestamps.format(src.getJoinedAt()));
        return dto;
    }
}
