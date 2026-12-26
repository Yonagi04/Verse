package com.yonagi.verse.modules.tenant.web.openapi;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.tenant.api.TenantSettingsRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantSettingsUpdateReqDTO;
import com.yonagi.verse.modules.tenant.service.TenantActivityQueryService;
import com.yonagi.verse.modules.tenant.service.TenantPlanQueryService;
import com.yonagi.verse.modules.tenant.service.TenantSettingsService;
import com.yonagi.verse.modules.tenant.web.dto.TenantActivityItemRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantActivityListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiCursorPageRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantActivityItemRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantPlanRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantSettingsRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 开放平台租户设置、套餐配额水位与动态审计控制器（接口 #17 ~ #20）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/tenants")
@RequiredArgsConstructor
public class TenantGovernanceOpenApiController {

    private final TenantSettingsService tenantSettingsService;
    private final TenantPlanQueryService tenantPlanQueryService;
    private final TenantActivityQueryService tenantActivityQueryService;

    /** #17 查询指定租户基础与治理设置快照。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/settings")
    public Result<OpenApiTenantSettingsRespDTO> getSettings(@CurrentUser Long userId,
                                                            @PathVariable Long tenantId) {
        return Results.success(toSettings(tenantSettingsService.getSettings(userId, tenantId)));
    }

    /** #18 全量更新指定租户设置快照（幂等 PUT 语义，仅管理员）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @PutMapping("/{tenantId}/settings")
    public Result<OpenApiTenantSettingsRespDTO> updateSettings(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestBody @Valid TenantSettingsUpdateReqDTO requestParam) {
        return Results.success(toSettings(tenantSettingsService.updateSettings(userId, tenantId, requestParam)));
    }

    /** #19 查询指定租户当前套餐权益、实时配额水位与软超限诊断（只读）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/plan")
    public Result<OpenApiTenantPlanRespDTO> getPlan(@CurrentUser Long userId,
                                                    @PathVariable Long tenantId) {
        return Results.success(toPlan(tenantPlanQueryService.getTenantPlan(userId, tenantId)));
    }

    /** #20 游标分页查询指定租户的操作动态审计流。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/activities")
    public Result<OpenApiCursorPageRespDTO<OpenApiTenantActivityItemRespDTO>> listActivities(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        TenantActivityListRespDTO page = tenantActivityQueryService.listActivities(userId, tenantId, limit, cursor);
        List<OpenApiTenantActivityItemRespDTO> items = page.getItems() == null
                ? List.of()
                : page.getItems().stream().map(this::toActivity).toList();
        return Results.success(new OpenApiCursorPageRespDTO<>(items, page.getNextCursor(), page.getHasMore()));
    }

    private OpenApiTenantSettingsRespDTO toSettings(TenantSettingsRespDTO src) {
        OpenApiTenantSettingsRespDTO dto = new OpenApiTenantSettingsRespDTO();
        dto.setTenantId(src.getTenantId() == null ? null : String.valueOf(src.getTenantId()));
        dto.setSettingsVersion(src.getSettingsVersion());
        dto.setType(src.getType());
        dto.setPlanTier(src.getPlanTier());
        dto.setName(src.getName());
        dto.setDescription(src.getDescription());
        dto.setJoinApprovalMode(src.getJoinApprovalMode());
        dto.setAuditEnabled(src.getAuditEnabled());
        dto.setEffectiveAuditEnabled(src.getEffectiveAuditEnabled());
        dto.setActivityRecordingEnabled(src.getActivityRecordingEnabled());
        dto.setEffectiveActivityRecordingEnabled(src.getEffectiveActivityRecordingEnabled());
        dto.setPlaygroundEnabled(src.getPlaygroundEnabled());
        dto.setRateLimitRpm(src.getRateLimitRpm());
        dto.setRateLimitTpm(src.getRateLimitTpm());
        dto.setMaxRpmCap(src.getMaxRpmCap());
        dto.setMaxTpmCap(src.getMaxTpmCap());
        dto.setRole(src.getRole());
        dto.setEditable(src.getEditable());
        return dto;
    }

    private OpenApiTenantPlanRespDTO toPlan(TenantPlanRespDTO src) {
        OpenApiTenantPlanRespDTO dto = new OpenApiTenantPlanRespDTO();
        dto.setTenantId(src.getTenantId());
        dto.setTenantName(src.getTenantName());
        dto.setTenantType(src.getTenantType());
        dto.setRole(src.getRole());
        dto.setPlanTier(src.getPlanTier());
        dto.setPlanDisplayName(src.getPlanDisplayName());
        dto.setPlanVersion(src.getPlanVersion());
        dto.setPlanUpdatedAt(OpenApiTimestamps.normalizeIso(src.getPlanUpdatedAt()));
        dto.setPlanExpireAt(OpenApiTimestamps.normalizeIso(src.getPlanExpireAt()));
        dto.setPlanGraceUntil(OpenApiTimestamps.normalizeIso(src.getPlanGraceUntil()));
        dto.setAutoRenewActive(src.getAutoRenewActive());
        dto.setEntitlement(src.getEntitlement());
        dto.setUsage(src.getUsage());
        dto.setSoftLockedItems(src.getSoftLockedItems() == null ? List.of() : src.getSoftLockedItems());
        return dto;
    }

    private OpenApiTenantActivityItemRespDTO toActivity(TenantActivityItemRespDTO src) {
        OpenApiTenantActivityItemRespDTO dto = new OpenApiTenantActivityItemRespDTO();
        dto.setEventId(src.getEventId());
        dto.setCategory(src.getCategory());
        dto.setActivityType(src.getActivityType());
        dto.setActorType(src.getActorType());
        dto.setActorUserId(src.getActorUserId() == null ? null : String.valueOf(src.getActorUserId()));
        dto.setActorUsername(src.getActorUsername());
        dto.setActorNickname(src.getActorNickname());
        dto.setTargetType(src.getTargetType());
        dto.setTargetId(src.getTargetId());
        dto.setTargetName(src.getTargetName());
        dto.setDetails(src.getDetails());
        dto.setOccurredAt(OpenApiTimestamps.format(src.getOccurredAt()));
        return dto;
    }
}
