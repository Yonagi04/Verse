package com.yonagi.verse.modules.notification.web.openapi;

import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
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
import com.yonagi.verse.modules.notification.service.NotificationService;
import com.yonagi.verse.modules.notification.web.dto.NotificationListReqDTO;
import com.yonagi.verse.modules.notification.web.dto.NotificationListRespDTO;
import com.yonagi.verse.modules.notification.web.dto.NotificationRecentListRespDTO;
import com.yonagi.verse.modules.notification.web.dto.NotificationUnreadCountRespDTO;
import com.yonagi.verse.modules.notification.web.openapi.dto.OpenApiNotificationDetailRespDTO;
import com.yonagi.verse.modules.notification.web.openapi.dto.OpenApiNotificationItemRespDTO;
import com.yonagi.verse.modules.notification.web.openapi.dto.OpenApiNotificationReadAllRespDTO;
import com.yonagi.verse.modules.notification.web.openapi.dto.OpenApiNotificationReadRespDTO;
import com.yonagi.verse.modules.notification.web.openapi.dto.OpenApiNotificationRecentItemRespDTO;
import com.yonagi.verse.modules.notification.web.openapi.dto.OpenApiNotificationUnreadCountRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

/**
 * 开放平台站内通知与租户近期公告消费控制器（第三阶段接口 #12 ~ #17）。
 *
 * <p>严格遵守 HTTP GET 无副作用原则：单条详情查询绝不隐式标已读；列表筛选参数在进入
 * {@code @QueryCached} 服务前完成白名单强校验，杜绝非法参数污染查询缓存键。</p>
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1")
@RequiredArgsConstructor
public class NotificationOpenApiController {

    private static final Set<String> VALID_TYPES = Set.of("SYSTEM", "ANNOUNCEMENT");
    private static final Set<String> VALID_SEVERITIES = Set.of("INFO", "WARNING", "CRITICAL");

    private final NotificationService notificationService;

    /** #12 分页查询本人近 90 天通知列表（含系统告警与租户公告；租户受限密钥禁止访问）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.NOTIFICATION_READ, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
    @GetMapping("/notifications")
    public Result<OpenApiPageRespDTO<OpenApiNotificationItemRespDTO>> listNotifications(
            @CurrentUser Long userId,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "20") Integer size,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) Boolean read) {
        PaginationPolicy.validate(page, size);
        String normalizedType = validateFilter(type, VALID_TYPES, "通知类型无效");
        String normalizedSeverity = validateFilter(severity, VALID_SEVERITIES, "通知严重级别无效");

        NotificationListReqDTO query = new NotificationListReqDTO();
        query.setPageNum(page);
        query.setPageSize(size);
        query.setType(normalizedType);
        query.setSeverity(normalizedSeverity);
        query.setIsRead(read == null ? null : (Boolean.TRUE.equals(read) ? 1 : 0));

        NotificationListRespDTO result = notificationService.getNotificationList(userId, query);
        long total = result == null || result.getTotal() == null ? 0L : result.getTotal();
        long totalPages = total == 0L ? 0L : (total + size - 1L) / size;
        List<OpenApiNotificationItemRespDTO> items = result == null || result.getRecords() == null
                ? List.of()
                : result.getRecords().stream().map(this::toItem).toList();
        return Results.success(new OpenApiPageRespDTO<>(page, size, total, totalPages, items));
    }

    /** #13 查询本人近 90 天未读通知计数（租户受限密钥禁止访问）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.NOTIFICATION_READ, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
    @GetMapping("/notifications/unread-count")
    public Result<OpenApiNotificationUnreadCountRespDTO> getUnreadCount(@CurrentUser Long userId) {
        NotificationUnreadCountRespDTO resp = notificationService.getUnreadNotificationCount(userId);
        long count = resp == null || resp.getCount() == null ? 0L : resp.getCount();
        return Results.success(new OpenApiNotificationUnreadCountRespDTO(count));
    }

    /** #14 纯只读查询本人单条通知详情（不触发已读状态写入；租户受限密钥禁止访问）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.NOTIFICATION_READ, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
    @GetMapping("/notifications/{notificationId}")
    public Result<OpenApiNotificationDetailRespDTO> getNotification(@CurrentUser Long userId,
                                                                    @PathVariable Long notificationId) {
        NotificationService.ReadOnlyNotificationDetail detail =
                notificationService.getNotificationReadOnly(userId, notificationId);
        return Results.success(new OpenApiNotificationDetailRespDTO(
                detail.notificationId() == null ? null : String.valueOf(detail.notificationId()),
                detail.type(),
                detail.severity(),
                detail.title(),
                detail.content(),
                detail.senderId() == null ? null : String.valueOf(detail.senderId()),
                detail.read(),
                OpenApiTimestamps.format(detail.readTime()),
                OpenApiTimestamps.format(detail.createTime())));
    }

    /** #15 显式将本人单条通知标记为已读（幂等；租户受限密钥禁止访问）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.NOTIFICATION_WRITE, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
    @PostMapping("/notifications/{notificationId}/read")
    public Result<OpenApiNotificationReadRespDTO> markAsRead(@CurrentUser Long userId,
                                                             @PathVariable Long notificationId) {
        notificationService.markNotificationRead(userId, notificationId);
        return Results.success(new OpenApiNotificationReadRespDTO(String.valueOf(notificationId), Boolean.TRUE));
    }

    /** #16 批量将本人近 90 天全部未读通知标记为已读（租户受限密钥禁止访问）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.NOTIFICATION_WRITE, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
    @PostMapping("/notifications/read-all")
    public Result<OpenApiNotificationReadAllRespDTO> markAllAsRead(@CurrentUser Long userId) {
        Integer marked = notificationService.readAllUnreadNotifications(userId);
        return Results.success(new OpenApiNotificationReadAllRespDTO(marked == null ? 0 : marked));
    }

    /** #17 查询指定租户近 24 小时租户公告列表（仅返回 ANNOUNCEMENT 类型；系统/预算告警请经 #12 拉取）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.NOTIFICATION_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/tenants/{tenantId}/notifications/recent")
    public Result<List<OpenApiNotificationRecentItemRespDTO>> getRecentTenantAnnouncements(
            @CurrentUser Long userId,
            @PathVariable Long tenantId) {
        NotificationRecentListRespDTO resp = notificationService.getRecentNotifications(userId, tenantId);
        List<OpenApiNotificationRecentItemRespDTO> items = resp == null || resp.getRecords() == null
                ? List.of()
                : resp.getRecords().stream().map(this::toRecentItem).toList();
        return Results.success(items);
    }

    private String validateFilter(String raw, Set<String> allowed, String errorMessage) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || !allowed.contains(trimmed)) {
            throw new ClientException(errorMessage, BaseErrorCode.CLIENT_ERROR);
        }
        return trimmed;
    }

    private OpenApiNotificationItemRespDTO toItem(NotificationListRespDTO.NotificationInfo src) {
        return new OpenApiNotificationItemRespDTO(
                src.getNotificationId() == null ? null : String.valueOf(src.getNotificationId()),
                src.getTitle(),
                src.getContent(),
                src.getType(),
                src.getSeverity(),
                Boolean.TRUE.equals(src.getIsRead()),
                OpenApiTimestamps.format(src.getCreateTime()));
    }

    private OpenApiNotificationRecentItemRespDTO toRecentItem(NotificationRecentListRespDTO.NotificationInfo src) {
        return new OpenApiNotificationRecentItemRespDTO(
                src.getNotificationId() == null ? null : String.valueOf(src.getNotificationId()),
                src.getTitle(),
                src.getContent(),
                src.getSeverity(),
                OpenApiTimestamps.format(src.getCreateTime()));
    }
}
