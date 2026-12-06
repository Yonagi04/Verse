package com.yonagi.verse.modules.tenant.web;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.modules.tenant.service.TenantMediaService;
import com.yonagi.verse.modules.tenant.web.dto.TenantBannerPresetReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantMediaUploadRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 租户 Logo 与封面媒体资源上传控制器。
 */
@RestController
@RequestMapping("/api/v1/tenants")
@RequiredArgsConstructor
public class TenantMediaController {

    private final TenantMediaService tenantMediaService;

    @PostMapping(value = "/{tenantId}/logo", consumes = "multipart/form-data")
    public Result<TenantMediaUploadRespDTO> uploadTenantLogo(@CurrentUser Long userId,
                                                             @PathVariable Long tenantId,
                                                             @RequestPart("file") MultipartFile file) {
        return Results.success(tenantMediaService.uploadLogo(userId, tenantId, file));
    }

    @PostMapping(value = "/{tenantId}/banner", consumes = "multipart/form-data")
    public Result<TenantMediaUploadRespDTO> uploadTenantBanner(@CurrentUser Long userId,
                                                               @PathVariable Long tenantId,
                                                               @RequestPart("file") MultipartFile file) {
        return Results.success(tenantMediaService.uploadBanner(userId, tenantId, file));
    }

    @PostMapping("/{tenantId}/banner/preset")
    public Result<TenantMediaUploadRespDTO> selectTenantBannerPreset(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestBody @Valid TenantBannerPresetReqDTO requestParam) {
        return Results.success(tenantMediaService.selectBannerPreset(userId, tenantId, requestParam.getPresetId()));
    }
}
