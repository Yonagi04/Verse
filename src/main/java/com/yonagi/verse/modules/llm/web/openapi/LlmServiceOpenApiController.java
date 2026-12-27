package com.yonagi.verse.modules.llm.web.openapi;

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
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.service.LlmManageService;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceAddReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceInfoRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceListRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceUpdateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.TagInfoRespDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmServiceCreateReqDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmServiceDetailRespDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmServiceItemRespDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmServicePatchReqDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmServiceStatusRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 开放平台 LLM 模型标签与服务治理控制器（第二批次接口 #11 ~ #17；不开放永久删除）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1")
@RequiredArgsConstructor
public class LlmServiceOpenApiController {

    private final LlmManageService llmManageService;

    /** #11 查询全局可用模型标签目录。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.LLM_READ, tenantScope = OpenApiTenantScopeMode.GLOBAL_CATALOG)
    @GetMapping("/llm/tags")
    public Result<List<TagInfoRespDTO>> listTags() {
        List<TagInfoRespDTO> tags = llmManageService.listTags();
        return Results.success(tags == null ? List.of() : tags);
    }

    /** #12 分页查询指定租户下的模型服务列表。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.LLM_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/tenants/{tenantId}/llm-services")
    public Result<OpenApiPageRespDTO<OpenApiLlmServiceItemRespDTO>> listServices(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "20") Integer size,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String tagCodes) {
        PaginationPolicy.validate(page, size, PaginationPolicy.MAX_PAGE_SIZE,
                LlmManageErrorCodeEnum.PAGINATION_PARAM_INVALID);
        LlmServiceListRespDTO result = llmManageService.listLlmService(userId, tenantId, page, size, keyword, tagCodes);
        List<OpenApiLlmServiceItemRespDTO> items = result.getServiceInfoList() == null
                ? List.of()
                : result.getServiceInfoList().stream().map(this::toItem).toList();
        return Results.success(new OpenApiPageRespDTO<>(
                result.getPage(),
                result.getPageSize(),
                result.getTotal(),
                result.getTotalPages(),
                items));
    }

    /** #13 查询指定模型服务详情（上游密钥脱敏返回）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.LLM_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/tenants/{tenantId}/llm-services/{serviceId}")
    public Result<OpenApiLlmServiceDetailRespDTO> getService(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long serviceId) {
        LlmServiceInfoRespDTO info = llmManageService.getLlmInfo(userId, tenantId, serviceId);
        return Results.success(toDetail(info));
    }

    /** #14 注册新的租户模型服务（仅管理员；同事务返回脱敏详情快照，201 Created）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.LLM_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PostMapping("/tenants/{tenantId}/llm-services")
    public ResponseEntity<Result<OpenApiLlmServiceDetailRespDTO>> createService(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestBody @Valid OpenApiLlmServiceCreateReqDTO requestParam) {
        LlmServiceAddReqDTO command = new LlmServiceAddReqDTO();
        command.setName(requestParam.getName());
        command.setProvider(requestParam.getProvider());
        command.setApiUrl(requestParam.getApiUrl());
        command.setApiKey(requestParam.getApiKey());
        command.setCredentialMode(requestParam.getCredentialMode());
        command.setProviderSettings(requestParam.getProviderSettings());
        command.setCapabilities(requestParam.getCapabilities());
        command.setModelName(requestParam.getModelName());
        command.setDescription(requestParam.getDescription());
        command.setRpm(requestParam.getRpm() != null && requestParam.getRpm() > 0 ? requestParam.getRpm() : null);
        command.setTpm(requestParam.getTpm() != null && requestParam.getTpm() > 0 ? requestParam.getTpm() : null);
        command.setTagCodes(requestParam.getTagCodes());
        command.setContextWindow(requestParam.getContextWindow());
        command.setMaxOutputTokens(requestParam.getMaxOutputTokens());
        command.setPricing(requestParam.getPricing());
        LlmServiceInfoRespDTO created = llmManageService.addLlmServiceForOpenApi(userId, tenantId, command);
        return ResponseEntity.status(HttpStatus.CREATED).body(Results.success(toDetail(created)));
    }

    /** #15 局部更新启用中的租户模型服务（仅管理员；同事务返回更新后脱敏详情快照）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.LLM_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PatchMapping("/tenants/{tenantId}/llm-services/{serviceId}")
    public Result<OpenApiLlmServiceDetailRespDTO> patchService(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long serviceId,
            @RequestBody @Valid OpenApiLlmServicePatchReqDTO requestParam) {
        LlmServiceUpdateReqDTO command = new LlmServiceUpdateReqDTO();
        command.setName(requestParam.getName());
        command.setApiUrl(requestParam.getApiUrl());
        command.setApiKey(requestParam.getApiKey());
        command.setCredentialMode(requestParam.getCredentialMode());
        command.setProviderSettings(requestParam.getProviderSettings());
        command.setCapabilities(requestParam.getCapabilities());
        command.setModelName(requestParam.getModelName());
        command.setDescription(requestParam.getDescription());
        command.setRpm(requestParam.getRpm());
        command.setTpm(requestParam.getTpm());
        command.setFallbackServiceId(parseFallbackServiceId(requestParam.getFallbackServiceId()));
        command.setTagCodes(requestParam.getTagCodes());
        command.setContextWindow(requestParam.getContextWindow());
        command.setMaxOutputTokens(requestParam.getMaxOutputTokens());
        command.setPricing(requestParam.getPricing());
        LlmServiceInfoRespDTO updated = llmManageService.updateLlmServiceForOpenApi(
                userId, tenantId, serviceId, command);
        return Results.success(toDetail(updated));
    }

    /** #16 停用指定租户模型服务（仅管理员）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.LLM_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PostMapping("/tenants/{tenantId}/llm-services/{serviceId}/disable")
    public Result<OpenApiLlmServiceStatusRespDTO> disableService(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long serviceId) {
        llmManageService.disableLlmService(userId, tenantId, serviceId);
        return Results.success(new OpenApiLlmServiceStatusRespDTO(String.valueOf(serviceId), Boolean.FALSE));
    }

    /** #17 启用指定租户模型服务（仅管理员）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.LLM_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PostMapping("/tenants/{tenantId}/llm-services/{serviceId}/enable")
    public Result<OpenApiLlmServiceStatusRespDTO> enableService(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long serviceId) {
        llmManageService.enableLlmService(userId, tenantId, serviceId);
        return Results.success(new OpenApiLlmServiceStatusRespDTO(String.valueOf(serviceId), Boolean.TRUE));
    }

    private Long parseFallbackServiceId(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            if (parsed < 0) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_FALLBACK_INVALID);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_FALLBACK_INVALID);
        }
    }

    private OpenApiLlmServiceItemRespDTO toItem(LlmServiceListRespDTO.LlmServiceInfo src) {
        OpenApiLlmServiceItemRespDTO dto = new OpenApiLlmServiceItemRespDTO();
        dto.setServiceId(src.getServiceId() == null ? null : String.valueOf(src.getServiceId()));
        dto.setName(src.getName());
        dto.setModelName(src.getModelName());
        dto.setProvider(src.getProvider());
        dto.setDescription(src.getDescription());
        boolean enabled = Integer.valueOf(1).equals(src.getStatus());
        dto.setStatus(enabled ? "ENABLED" : "DISABLED");
        dto.setEnabled(enabled);
        dto.setCreatedByUsername(src.getCreatedByUsername());
        dto.setTagCodes(src.getTagCodes() == null ? List.of() : src.getTagCodes());
        dto.setContextWindow(src.getContextWindow());
        dto.setMaxOutputTokens(src.getMaxOutputTokens());
        dto.setBillingStatus(src.getBillingStatus());
        dto.setCurrency(src.getCurrency());
        dto.setCapabilities(src.getCapabilities() == null ? List.of() : src.getCapabilities());
        return dto;
    }

    private OpenApiLlmServiceDetailRespDTO toDetail(LlmServiceInfoRespDTO src) {
        OpenApiLlmServiceDetailRespDTO dto = new OpenApiLlmServiceDetailRespDTO();
        dto.setServiceId(src.getServiceId() == null ? null : String.valueOf(src.getServiceId()));
        dto.setName(src.getName());
        dto.setProvider(src.getProvider());
        dto.setApiUrl(src.getApiUrl());
        dto.setMaskedApiKey(src.getApiKey());
        dto.setCredentialMode(src.getCredentialMode());
        dto.setProviderSettings(src.getProviderSettings());
        dto.setCapabilities(src.getCapabilities() == null ? List.of() : src.getCapabilities());
        dto.setModelName(src.getModelName());
        dto.setDescription(src.getDescription());
        boolean enabled = Integer.valueOf(1).equals(src.getStatus());
        dto.setStatus(enabled ? "ENABLED" : "DISABLED");
        dto.setEnabled(enabled);
        dto.setRateLimitRpm(src.getRateLimitRpm());
        dto.setRateLimitTpm(src.getRateLimitTpm());
        dto.setFallbackServiceId(src.getFallbackServiceId() == null ? null : String.valueOf(src.getFallbackServiceId()));
        dto.setCreatedByUsername(src.getCreatedByUsername());
        dto.setCreatedAt(OpenApiTimestamps.format(src.getCreateTime()));
        dto.setTagCodes(src.getTagCodes() == null ? List.of() : src.getTagCodes());
        dto.setContextWindow(src.getContextWindow());
        dto.setMaxOutputTokens(src.getMaxOutputTokens());
        dto.setPricing(src.getPricing());
        return dto;
    }
}
