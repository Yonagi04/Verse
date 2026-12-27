package com.yonagi.verse.modules.openapi.web;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.modules.openapi.service.OpenApiKeyService;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyCreateReqDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyCreateRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyPageRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyRenameReqDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyRenameRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiScopeCatalogRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 控制台个人中心 OpenAPI 密钥管理控制器（仅接受登录态 JWT 鉴权，禁止 OpenAPI Key 自身调用）。
 */
@RestController
@RequestMapping("/api/v1/openapi-keys")
@RequiredArgsConstructor
public class OpenApiKeyController {

    private final OpenApiKeyService openApiKeyService;

    /**
     * 查询控制台 OpenAPI 权限 Scope 目录与推荐预设模板（纯内存只读，单一真相源）。
     */
    @GetMapping("/scopes")
    public Result<OpenApiScopeCatalogRespDTO> listScopeCatalog() {
        return Results.success(openApiKeyService.listScopeCatalog());
    }

    /**
     * 创建新的 OpenAPI 密钥；响应头强制禁用缓存，完整明文仅返回一次。
     */
    @PostMapping
    public ResponseEntity<Result<OpenApiKeyCreateRespDTO>> createKey(@CurrentUser Long userId,
                                                                     @RequestBody @Valid OpenApiKeyCreateReqDTO requestParam) {
        OpenApiKeyCreateRespDTO created = openApiKeyService.createKey(userId, requestParam);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(Results.success(created));
    }

    /**
     * 分页查询当前登录用户的 OpenAPI 密钥脱敏元数据列表。
     */
    @GetMapping
    public Result<OpenApiKeyPageRespDTO> listKeys(@CurrentUser Long userId,
                                                  @RequestParam(required = false, defaultValue = "1") Integer pageNum,
                                                  @RequestParam(required = false, defaultValue = "20") Integer pageSize,
                                                  @RequestParam(required = false, defaultValue = "ALL") String status) {
        return Results.success(openApiKeyService.listKeys(userId, pageNum, pageSize, status));
    }

    /**
     * 修改指定有效 OpenAPI 密钥的名称。
     */
    @PostMapping("/{keyId}/rename")
    public Result<OpenApiKeyRenameRespDTO> renameKey(@CurrentUser Long userId,
                                                     @PathVariable Long keyId,
                                                     @RequestBody @Valid OpenApiKeyRenameReqDTO requestParam) {
        return Results.success(openApiKeyService.renameKey(userId, keyId, requestParam));
    }

    /**
     * 吊销指定的 OpenAPI 密钥（立即生效，不可恢复）。
     */
    @PostMapping("/{keyId}/revoke")
    public Result<Boolean> revokeKey(@CurrentUser Long userId,
                                     @PathVariable Long keyId) {
        return Results.success(openApiKeyService.revokeKey(userId, keyId));
    }
}
