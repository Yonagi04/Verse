package com.yonagi.verse.modules.tenant.web.openapi;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.tenant.service.TenantCrudService;
import com.yonagi.verse.modules.tenant.service.TenantOverviewService;
import com.yonagi.verse.modules.tenant.web.dto.TenantCreateReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantOverviewRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantSendNotificationReqDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantCreateReqDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantDetailRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantNotificationReqDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantNotificationSentRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantOverviewRespDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantPatchReqDTO;
import com.yonagi.verse.modules.tenant.web.openapi.dto.OpenApiTenantSummaryRespDTO;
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
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 开放平台租户基础生命周期、概览与公告控制器（接口 #1 ~ #6）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/tenants")
@RequiredArgsConstructor
public class TenantOpenApiController {

    private final TenantCrudService tenantCrudService;
    private final TenantOverviewService tenantOverviewService;

    /** #1 查询当前用户已加入的租户列表（纯只读无状态，不读写浏览器活跃租户）。 */
    @GetMapping
    public Result<List<OpenApiTenantSummaryRespDTO>> listTenants(@CurrentUser Long userId) {
        List<TenantInfoListRespDTO> rows = tenantCrudService.listTenantsForOpenApi(userId);
        List<OpenApiTenantSummaryRespDTO> items = rows.stream()
                .map(this::toSummary)
                .toList();
        return Results.success(items);
    }

    /** #2 创建新的团队租户（返回新建 tenantId，不修改浏览器活跃租户）。 */
    @PostMapping
    public ResponseEntity<Result<OpenApiTenantDetailRespDTO>> createTenant(
            @CurrentUser Long userId,
            @RequestBody @Valid OpenApiTenantCreateReqDTO requestParam) {
        TenantCreateReqDTO command = new TenantCreateReqDTO();
        command.setName(requestParam.getName());
        command.setDescription(requestParam.getDescription());
        TenantInfoRespDTO created = tenantCrudService.createTeamTenantForOpenApi(userId, command);
        return ResponseEntity.status(HttpStatus.CREATED).body(Results.success(toDetail(created)));
    }

    /** #3 查询指定租户详情。 */
    @GetMapping("/{tenantId}")
    public Result<OpenApiTenantDetailRespDTO> getTenant(@CurrentUser Long userId,
                                                        @PathVariable Long tenantId) {
        TenantInfoRespDTO info = tenantCrudService.getTenantInfo(userId, tenantId);
        return Results.success(toDetail(info));
    }

    /** #4 局部更新指定租户基础资料（支持三态 PATCH：省略字段保留原值，description 显式 null 清空）。 */
    @PatchMapping("/{tenantId}")
    public Result<OpenApiTenantDetailRespDTO> patchTenant(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestBody @Valid OpenApiTenantPatchReqDTO requestParam) {
        TenantInfoRespDTO updated = tenantCrudService.patchTenantProfile(
                userId,
                tenantId,
                requestParam.hasName(),
                requestParam.getName(),
                requestParam.hasDescription(),
                requestParam.getDescription());
        return Results.success(toDetail(updated));
    }

    /** #5 查询指定租户近 30 天聚合概览。 */
    @GetMapping("/{tenantId}/overview")
    public Result<OpenApiTenantOverviewRespDTO> getTenantOverview(@CurrentUser Long userId,
                                                                  @PathVariable Long tenantId) {
        TenantOverviewRespDTO.Detail detail = tenantOverviewService.detail(userId, tenantId);
        return Results.success(toOverview(detail));
    }

    /** #6 向指定团队租户内成员发送公告通知。 */
    @PostMapping("/{tenantId}/notifications")
    public ResponseEntity<Result<OpenApiTenantNotificationSentRespDTO>> sendNotification(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestBody @Valid OpenApiTenantNotificationReqDTO requestParam) {
        TenantSendNotificationReqDTO command = new TenantSendNotificationReqDTO();
        command.setSeverity(requestParam.getSeverity());
        command.setTitle(requestParam.getTitle());
        command.setContent(requestParam.getContent());
        command.setReceiverType(requestParam.getReceiverType());
        tenantCrudService.sendNotificationInTenant(userId, tenantId, command);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Results.success(new OpenApiTenantNotificationSentRespDTO(Boolean.TRUE)));
    }

    private OpenApiTenantSummaryRespDTO toSummary(TenantInfoListRespDTO src) {
        OpenApiTenantSummaryRespDTO dto = new OpenApiTenantSummaryRespDTO();
        dto.setTenantId(src.getTenantId() == null ? null : String.valueOf(src.getTenantId()));
        dto.setName(src.getName());
        dto.setType(src.getType());
        dto.setPlanTier(src.getPlanTier());
        dto.setRole(src.getRole());
        dto.setJoinedAt(OpenApiTimestamps.format(src.getJoinedAt()));
        return dto;
    }

    private OpenApiTenantDetailRespDTO toDetail(TenantInfoRespDTO src) {
        OpenApiTenantDetailRespDTO dto = new OpenApiTenantDetailRespDTO();
        dto.setTenantId(src.getTenantId() == null ? null : String.valueOf(src.getTenantId()));
        dto.setName(src.getName());
        dto.setType(src.getType());
        dto.setPlanTier(src.getPlanTier());
        dto.setDescription(src.getDescription());
        dto.setRole(src.getRole());
        dto.setMemberCount(src.getMemberCount());
        dto.setAuditEnabled(Integer.valueOf(1).equals(src.getAuditEnabled()));
        return dto;
    }

    private OpenApiTenantOverviewRespDTO toOverview(TenantOverviewRespDTO.Detail src) {
        OpenApiTenantOverviewRespDTO dto = new OpenApiTenantOverviewRespDTO();
        dto.setTenantId(src.getTenantId() == null ? null : String.valueOf(src.getTenantId()));
        dto.setMemberCount(src.getMemberCount());
        dto.setAvailableServiceCount(src.getAvailableServiceCount());
        dto.setPendingJoinRequestCount(src.getPendingJoinRequestCount());
        dto.setUsage(src.getUsage());
        dto.setFrom(OpenApiTimestamps.normalizeIso(src.getFrom()));
        dto.setTo(OpenApiTimestamps.normalizeIso(src.getTo()));
        dto.setUpdatedAt(OpenApiTimestamps.normalizeIso(src.getUpdatedAt()));
        dto.setDataDelayMinutes(src.getDataDelayMinutes());
        if (src.getRecentActivities() != null) {
            dto.setRecentActivities(src.getRecentActivities().stream().map(act -> {
                TenantOverviewRespDTO.Activity copy = new TenantOverviewRespDTO.Activity();
                copy.setType(act.getType());
                copy.setTitle(act.getTitle());
                copy.setOccurredAt(OpenApiTimestamps.normalizeIso(act.getOccurredAt()));
                return copy;
            }).toList());
        }
        return dto;
    }
}
