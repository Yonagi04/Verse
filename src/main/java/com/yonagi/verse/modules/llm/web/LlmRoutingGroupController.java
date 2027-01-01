package com.yonagi.verse.modules.llm.web;

import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.modules.llm.service.routing.LlmRoutingGroupService;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupCreateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupItemRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupListRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupUpdateReqDTO;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 租户自定义命名路由组（Named Route Groups）控制面 API（租户上下文由服务端可信认证上下文解析）。
 */
@RestController
@RequestMapping("/api/v1/llm-routing/groups")
@RequiredArgsConstructor
public class LlmRoutingGroupController {

    private final LlmRoutingGroupService routeGroupService;

    /**
     * 查询当前租户全部自定义命名路由组及套餐配额概览（全成员可读）。
     */
    @GetMapping
    public Result<LlmRouteGroupListRespDTO> listGroups() {
        UserContext ctx = requireContext();
        return Results.success(routeGroupService.listGroups(ctx.getUserId(), ctx.getCurrentTenantId()));
    }

    /**
     * 创建自定义命名路由组（仅管理员 + 标准版/尊享版 + 套餐数量配额校验）。
     */
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/create")
    public Result<LlmRouteGroupItemRespDTO> createGroup(
            @RequestBody @Valid LlmRouteGroupCreateReqDTO requestParam) {
        UserContext ctx = requireContext();
        return Results.success(routeGroupService.createGroup(
                ctx.getUserId(), ctx.getCurrentTenantId(), requestParam));
    }

    /**
     * 更新自定义命名路由组配置与候选模型集合（仅管理员 + 标准版/尊享版 + 乐观锁）。
     */
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/{policyId}/update")
    public Result<LlmRouteGroupItemRespDTO> updateGroup(
            @PathVariable Long policyId,
            @RequestBody @Valid LlmRouteGroupUpdateReqDTO requestParam) {
        UserContext ctx = requireContext();
        return Results.success(routeGroupService.updateGroup(
                ctx.getUserId(), ctx.getCurrentTenantId(), policyId, requestParam));
    }

    /**
     * 删除自定义命名路由组及其成员关联（仅管理员；内置默认 auto 组不可删除）。
     */
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/{policyId}/delete")
    public Result<Boolean> deleteGroup(@PathVariable Long policyId) {
        UserContext ctx = requireContext();
        return Results.success(routeGroupService.deleteGroup(
                ctx.getUserId(), ctx.getCurrentTenantId(), policyId));
    }

    private UserContext requireContext() {
        UserContext ctx = UserContextHolder.get();
        if (ctx == null || ctx.getUserId() == null) {
            throw new ClientException(BaseErrorCode.TOKEN_INVALID);
        }
        if (ctx.getCurrentTenantId() == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        return ctx;
    }
}
