package com.yonagi.verse.modules.llm.web;

import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.service.routing.LlmRoutingManageService;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRoutePolicyRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRoutePolicyUpdateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmServiceRouteProfileUpdateReqDTO;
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
 * 租户智能模型路由控制面 API（租户上下文由服务端可信认证上下文解析）。
 */
@RestController
@RequestMapping("/api/v1/llm-routing")
@RequiredArgsConstructor
public class LlmRoutingController {

    private final LlmRoutingManageService routingManageService;

    /**
     * 查询当前租户智能路由策略与全部启用模型的合并画像（全套餐可读，免费版返回 entitled=false）。
     */
    @GetMapping("/policy")
    public Result<LlmRoutePolicyRespDTO> getPolicy() {
        UserContext ctx = requireContext();
        return Results.success(routingManageService.getPolicy(ctx.getUserId(), ctx.getCurrentTenantId()));
    }

    /**
     * 更新当前租户智能路由策略（仅管理员 + 标准版/尊享版 + 乐观锁）。
     */
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/policy/update")
    public Result<LlmRoutePolicyRespDTO> updatePolicy(@RequestBody @Valid LlmRoutePolicyUpdateReqDTO requestParam) {
        UserContext ctx = requireContext();
        return Results.success(routingManageService.updatePolicy(
                ctx.getUserId(), ctx.getCurrentTenantId(), requestParam));
    }

    /**
     * 更新单个 LLM 服务的智能路由参与状态与能力画像覆写（仅管理员 + 标准版/尊享版）。
     */
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    @PostMapping("/models/{serviceId}/profile/update")
    public Result<Boolean> updateModelProfile(@PathVariable Long serviceId,
                                              @RequestBody @Valid LlmServiceRouteProfileUpdateReqDTO requestParam) {
        UserContext ctx = requireContext();
        if (serviceId == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_ID_IS_NULL);
        }
        return Results.success(routingManageService.updateModelProfile(
                ctx.getUserId(), ctx.getCurrentTenantId(), serviceId, requestParam));
    }

    /**
     * 只读 Dry-Run 智能路由模拟评估（零上游调用、零限流与预算副作用）。
     */
    @PostMapping("/simulate")
    public Result<LlmRouteSimulateRespDTO> simulate(@RequestBody @Valid LlmRouteSimulateReqDTO requestParam) {
        UserContext ctx = requireContext();
        return Results.success(routingManageService.simulate(
                ctx.getUserId(), ctx.getCurrentTenantId(), requestParam));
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
