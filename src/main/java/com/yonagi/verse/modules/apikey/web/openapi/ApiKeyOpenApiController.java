package com.yonagi.verse.modules.apikey.web.openapi;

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
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.service.ApiKeyService;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyCreateReqDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyListRespDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyPageRespDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyRespDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyUpdateReqDTO;
import com.yonagi.verse.modules.apikey.web.openapi.dto.OpenApiApiKeyCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.web.openapi.dto.OpenApiApiKeyCreateReqDTO;
import com.yonagi.verse.modules.apikey.web.openapi.dto.OpenApiApiKeyCreatedRespDTO;
import com.yonagi.verse.modules.apikey.web.openapi.dto.OpenApiApiKeyItemRespDTO;
import com.yonagi.verse.modules.apikey.web.openapi.dto.OpenApiApiKeyRemovedRespDTO;
import com.yonagi.verse.modules.apikey.web.openapi.dto.OpenApiApiKeyUpdateReqDTO;
import com.yonagi.verse.modules.apikey.web.openapi.dto.OpenApiApiKeyUpdatedRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 开放平台 LLM API Key 管理与成本水位查询控制器（第二批次接口 #1 ~ #5）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/tenants")
@RequiredArgsConstructor
public class ApiKeyOpenApiController {

    private static final String DEFAULT_SECURITY_NOTICE =
            "请妥善保管此 API Key 明文，它仅在创建时展示一次；如遗失请吊销后重新创建。";

    private final ApiKeyService apiKeyService;

    /** #1 分页查询当前用户在指定租户下本人名下的未吊销 LLM API Key 列表（ACTIVE / EXPIRED）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.APIKEY_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/api-keys")
    public Result<OpenApiPageRespDTO<OpenApiApiKeyItemRespDTO>> listApiKeys(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "20") Integer size) {
        PaginationPolicy.validate(page, size);
        ApiKeyPageRespDTO result = apiKeyService.listApiKeys(userId, tenantId, page, size);
        List<OpenApiApiKeyItemRespDTO> items = result.getRecords() == null
                ? List.of()
                : result.getRecords().stream().map(this::toItem).toList();
        return Results.success(new OpenApiPageRespDTO<>(
                result.getPage(),
                result.getPageSize(),
                result.getTotal(),
                result.getTotalPages(),
                items));
    }

    /** #2 创建新的 LLM API Key（201 Created + 禁缓存头，仅本次返回完整 sk_ 明文）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.APIKEY_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PostMapping("/{tenantId}/api-keys")
    public ResponseEntity<Result<OpenApiApiKeyCreatedRespDTO>> createApiKey(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestBody @Valid OpenApiApiKeyCreateReqDTO requestParam) {
        ApiKeyCreateReqDTO command = new ApiKeyCreateReqDTO();
        command.setName(requestParam.getName());
        command.setExpiresAt(OpenApiTimestamps.toTruncatedSecondDate(requestParam.getExpiresAt()));
        command.setRpm(requestParam.getRpm());
        command.setTpm(requestParam.getTpm());
        command.setCostLimit(requestParam.getCostLimit());
        ApiKeyRespDTO created = apiKeyService.createApiKey(userId, tenantId, command);
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(Results.success(toCreated(created)));
    }

    /** #3 全量更新本人名下有效或已过期的 LLM API Key 配置（PUT 语义）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.APIKEY_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PutMapping("/{tenantId}/api-keys/{apiKeyId}")
    public Result<OpenApiApiKeyUpdatedRespDTO> updateApiKey(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long apiKeyId,
            @RequestBody @Valid OpenApiApiKeyUpdateReqDTO requestParam) {
        ApiKeyUpdateReqDTO command = new ApiKeyUpdateReqDTO();
        command.setName(requestParam.getName());
        command.setExpiresAt(OpenApiTimestamps.toTruncatedSecondDate(requestParam.getExpiresAt()));
        command.setRpm(requestParam.getRpm());
        command.setTpm(requestParam.getTpm());
        command.setCostLimit(requestParam.getCostLimit());
        apiKeyService.updateApiKey(userId, tenantId, apiKeyId, command);
        return Results.success(new OpenApiApiKeyUpdatedRespDTO(String.valueOf(apiKeyId), Boolean.TRUE));
    }

    /** #4 吊销本人名下的 LLM API Key（立即生效，不可恢复）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.APIKEY_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @DeleteMapping("/{tenantId}/api-keys/{apiKeyId}")
    public Result<OpenApiApiKeyRemovedRespDTO> revokeApiKey(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long apiKeyId) {
        apiKeyService.revokeApiKey(userId, tenantId, apiKeyId);
        return Results.success(new OpenApiApiKeyRemovedRespDTO(
                Boolean.TRUE,
                String.valueOf(tenantId),
                String.valueOf(apiKeyId)));
    }

    /** #5 查询本人名下指定 LLM API Key 的实时成本预算水位（不缓存）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.APIKEY_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/api-keys/{apiKeyId}/cost-status")
    public Result<OpenApiApiKeyCostStatusRespDTO> getCostStatus(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @PathVariable Long apiKeyId) {
        ApiKeyCostStatusRespDTO status = apiKeyService.costStatus(userId, tenantId, apiKeyId);
        return Results.success(OpenApiApiKeyCostStatusRespDTO.from(status));
    }

    private OpenApiApiKeyCreatedRespDTO toCreated(ApiKeyRespDTO src) {
        OpenApiApiKeyCreatedRespDTO dto = new OpenApiApiKeyCreatedRespDTO();
        dto.setApiKeyId(src.getApiKeyId() == null ? null : String.valueOf(src.getApiKeyId()));
        dto.setName(src.getName());
        dto.setApiKey(src.getApiKey());
        dto.setExpiresAt(OpenApiTimestamps.format(src.getExpiresAt()));
        dto.setCostLimit(src.getCostLimit());
        String notice = src.getCreateKeyMessage();
        dto.setSecurityNotice(notice != null && !notice.isBlank() ? notice : DEFAULT_SECURITY_NOTICE);
        return dto;
    }

    private OpenApiApiKeyItemRespDTO toItem(ApiKeyListRespDTO src) {
        OpenApiApiKeyItemRespDTO dto = new OpenApiApiKeyItemRespDTO();
        dto.setApiKeyId(src.getApiKeyId() == null ? null : String.valueOf(src.getApiKeyId()));
        dto.setName(src.getName());
        dto.setKeyPrefix(src.getKeyPrefix());
        dto.setStatus(toStatusLabel(src.getStatus()));
        dto.setLastUsedAt(OpenApiTimestamps.format(src.getLastUsedAt()));
        dto.setExpiresAt(OpenApiTimestamps.format(src.getExpiresAt()));
        dto.setRateLimitRpm(src.getRateLimitRpm());
        dto.setRateLimitTpm(src.getRateLimitTpm());
        dto.setCreatedAt(OpenApiTimestamps.format(src.getCreateTime()));
        dto.setCostLimit(src.getCostLimit());
        return dto;
    }

    private String toStatusLabel(Integer status) {
        if (Integer.valueOf(1).equals(status)) {
            return "ACTIVE";
        }
        if (Integer.valueOf(2).equals(status)) {
            return "EXPIRED";
        }
        return "REVOKED";
    }
}
