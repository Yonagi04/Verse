package com.yonagi.verse.modules.llm.web.openapi;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.common.web.OpenApiPageRespDTO;
import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.llm.domain.LlmAuditErrorCodeEnum;
import com.yonagi.verse.modules.llm.service.LlmAuditService;
import com.yonagi.verse.modules.llm.web.dto.LlmAuditDetailRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmAuditListRespDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmAuditDetailRespDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmAuditItemRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 开放平台模型调用审计查询控制器（第二批次接口 #18 ~ #19）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/tenants")
@RequiredArgsConstructor
public class LlmAuditOpenApiController {

    private final LlmAuditService llmAuditService;

    /** #18 分页查询指定租户的模型调用审计记录（管理员可按 userId 筛选，普通成员强制限定本人）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.AUDIT_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/llm-audits")
    public Result<OpenApiPageRespDTO<OpenApiLlmAuditItemRespDTO>> listAudits(
            @CurrentUser UserContext context,
            @PathVariable Long tenantId,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "20") Integer size,
            @RequestParam(required = false) Long userId) {
        PaginationPolicy.validate(page, size, PaginationPolicy.MAX_PAGE_SIZE,
                LlmAuditErrorCodeEnum.AUDIT_PAGINATION_PARAM_INVALID);
        LlmAuditListRespDTO result = llmAuditService.listAudit(context, tenantId, page, size, userId);
        List<OpenApiLlmAuditItemRespDTO> items = result.getAuditList() == null
                ? List.of()
                : result.getAuditList().stream().map(this::toItem).toList();
        return Results.success(new OpenApiPageRespDTO<>(
                result.getPage(),
                result.getPageSize(),
                result.getTotal(),
                result.getTotalPages(),
                items));
    }

    /** #19 查询指定模型调用审计详情（回源对象存储完整内容；Playground 来源自动置空）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.AUDIT_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/llm-audits/{auditId}")
    public Result<OpenApiLlmAuditDetailRespDTO> getAuditDetail(
            @CurrentUser UserContext context,
            @PathVariable Long tenantId,
            @PathVariable Long auditId) {
        LlmAuditDetailRespDTO detail = llmAuditService.getAuditDetail(context, tenantId, auditId);
        return Results.success(toDetail(detail));
    }

    private OpenApiLlmAuditItemRespDTO toItem(LlmAuditListRespDTO.LlmAuditInfo src) {
        OpenApiLlmAuditItemRespDTO dto = new OpenApiLlmAuditItemRespDTO();
        dto.setAuditId(src.getId() == null ? null : String.valueOf(src.getId()));
        dto.setRequestId(src.getRequestId());
        dto.setUserId(src.getUserId() == null ? null : String.valueOf(src.getUserId()));
        dto.setUsername(src.getUsername());
        dto.setModel(src.getModel());
        dto.setPromptPreview(src.getPromptPreview());
        dto.setResponsePreview(src.getResponsePreview());
        dto.setPromptTokens(src.getPromptTokens());
        dto.setCompletionTokens(src.getCompletionTokens());
        dto.setTotalTokens(src.getTotalTokens());
        dto.setLatencyMs(src.getLatencyMs());
        dto.setStatus(src.getStatus());
        dto.setErrorCode(src.getErrorCode());
        dto.setCreatedAt(OpenApiTimestamps.format(src.getCreateTime()));
        return dto;
    }

    private OpenApiLlmAuditDetailRespDTO toDetail(LlmAuditDetailRespDTO src) {
        OpenApiLlmAuditDetailRespDTO dto = new OpenApiLlmAuditDetailRespDTO();
        dto.setAuditId(src.getId() == null ? null : String.valueOf(src.getId()));
        dto.setRequestId(src.getRequestId());
        dto.setUserId(src.getUserId() == null ? null : String.valueOf(src.getUserId()));
        dto.setUsername(src.getUsername());
        dto.setModel(src.getModel());
        dto.setPromptPreview(src.getPromptPreview());
        dto.setResponsePreview(src.getResponsePreview());
        dto.setPromptTokens(src.getPromptTokens());
        dto.setCompletionTokens(src.getCompletionTokens());
        dto.setTotalTokens(src.getTotalTokens());
        dto.setLatencyMs(src.getLatencyMs());
        dto.setStatus(src.getStatus());
        dto.setErrorCode(src.getErrorCode());
        dto.setCreatedAt(OpenApiTimestamps.format(src.getCreateTime()));
        dto.setPrompt(src.getPrompt());
        dto.setResponse(src.getResponse());
        return dto;
    }
}
