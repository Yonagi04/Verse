package com.yonagi.verse.modules.llm.web;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.modules.llm.service.LlmManageService;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceAddReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceUpdateReqDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 当前租户上下文下的模型服务创建与更新入口，原从 {@code LlmCostBudgetController} 拆分以保持模块边界清晰。
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/llm-services")
public class LlmServiceCommandController {

    private final LlmManageService models;

    @PostMapping("/create")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    public Result<Boolean> create(@RequestBody @Valid LlmServiceAddReqDTO request) {
        var actor = UserContextHolder.get();
        return Results.success(models.addLlmService(actor.getUserId(), actor.getCurrentTenantId(), request));
    }

    @PostMapping("/{serviceId}/update")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    public Result<Boolean> update(@PathVariable Long serviceId,
                                  @RequestBody @Valid LlmServiceUpdateReqDTO request) {
        var actor = UserContextHolder.get();
        return Results.success(models.updateLlmService(
                actor.getUserId(), actor.getCurrentTenantId(), serviceId, request));
    }
}
