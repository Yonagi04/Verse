package com.yonagi.verse.modules.usage.service;

import com.yonagi.verse.modules.usage.api.UsageBreakdownDimension;
import com.yonagi.verse.modules.usage.api.UsageExportType;
import com.yonagi.verse.modules.usage.api.UsageGranularity;
import com.yonagi.verse.modules.usage.api.UsageReportingErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.apikey.api.ApiKeyLookupPort;
import com.yonagi.verse.common.cache.QueryAccessPolicy;
import com.yonagi.verse.modules.usage.infra.config.UsageReportingProperties;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.enums.*;
import com.yonagi.verse.common.security.AuthTypeEnum;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.usage.api.UsageModelCatalogPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import java.time.*;
import java.time.temporal.*;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 报表授权与过滤条件的权威实现，不依赖结果缓存或报表 Service。 */
@Component
public class UsageReportAccessPolicy implements QueryAccessPolicy {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private final TenantMembershipPort userTenantService;
    private final UsageReportingProperties properties;
    private final ApiKeyLookupPort apiKeyLookup;
    private final UsageModelCatalogPort modelCatalog;
    private final TenantAccessPort tenantAccess;

    @Autowired
    public UsageReportAccessPolicy(TenantMembershipPort userTenantService,
                                   UsageReportingProperties properties,
                                   ApiKeyLookupPort apiKeyLookup,
                                   UsageModelCatalogPort modelCatalog,
                                   TenantAccessPort tenantAccess) {
        this(userTenantService, properties, apiKeyLookup, modelCatalog,
                Objects.requireNonNull(tenantAccess, "tenantAccess"), true);
    }

    /** 兼容既有四参单测构造器（生产环境由 Spring 调用 @Autowired 全参构造器强制注入）。 */
    public UsageReportAccessPolicy(TenantMembershipPort userTenantService,
                                   UsageReportingProperties properties,
                                   ApiKeyLookupPort apiKeyLookup,
                                   UsageModelCatalogPort modelCatalog) {
        this(userTenantService, properties, apiKeyLookup, modelCatalog, null, false);
    }

    private UsageReportAccessPolicy(TenantMembershipPort userTenantService,
                                    UsageReportingProperties properties,
                                    ApiKeyLookupPort apiKeyLookup,
                                    UsageModelCatalogPort modelCatalog,
                                    TenantAccessPort tenantAccess,
                                    boolean ignored) {
        this.userTenantService = userTenantService;
        this.properties = properties;
        this.apiKeyLookup = apiKeyLookup;
        this.modelCatalog = modelCatalog;
        this.tenantAccess = tenantAccess;
    }

    public UsageReportFilter resolveFilter(UserContext context, Long tenantId, UsageGranularity granularity,
        LocalDateTime from, LocalDateTime to, Long requestedUserId, Long apiKeyId, Long serviceId) {
        return resolveFilter(context, tenantId, granularity, from, to, requestedUserId, apiKeyId, serviceId, null, false);
    }

    /** 供工作台固定 24 小时 / 今日概览使用，放行内建 HOUR 聚合且仍受权限与范围校验。 */
    public UsageReportFilter resolveDashboardFilter(UserContext context, Long tenantId, UsageGranularity granularity,
        LocalDateTime from, LocalDateTime to) {
        return resolveFilter(context, tenantId, granularity, from, to, null, null, null, null, true);
    }

    public UsageReportFilter resolveExportFilter(UserContext context, Long tenantId, UsageGranularity granularity,
        LocalDateTime from, LocalDateTime to, Long requestedUserId, Long apiKeyId, Long serviceId, UsageExportType type) {
        return resolveFilter(context, tenantId, granularity, from, to, requestedUserId, apiKeyId, serviceId, type, false);
    }

    private UsageReportFilter resolveFilter(UserContext context, Long tenantId, UsageGranularity granularity,
        LocalDateTime from, LocalDateTime to, Long requestedUserId, Long apiKeyId, Long serviceId,
        UsageExportType exportType, boolean dashboardMode) {
        RoleEnum role = requireRole(context, tenantId);
        TenantPlanEntitlement entitlement = resolveEntitlement(tenantId);
        if (entitlement != null) {
            if (exportType != null) {
                if (!entitlement.usageSummaryExportEnabled()) {
                    throw new ClientException("当前方案不支持导出用量报表，请升级至标准版或尊享版",
                            TenantPlanErrorCodeEnum.PLAN_EXPORT_NOT_ALLOWED);
                }
                if (exportType == UsageExportType.RAW && !entitlement.usageRawExportEnabled()) {
                    throw new ClientException("当前方案不支持逐请求明细（RAW）导出，请升级至尊享版",
                            TenantPlanErrorCodeEnum.PLAN_EXPORT_NOT_ALLOWED);
                }
            }
            if (!dashboardMode && !entitlement.usageAllGranularitiesEnabled() && granularity != UsageGranularity.DAY) {
                throw new ClientException("免费版自定义用量统计仅支持按日（DAY）粒度查询，请升级方案",
                        TenantPlanErrorCodeEnum.PLAN_USAGE_WINDOW_EXCEEDED);
            }
        }
        boolean canReadAll = role.isAdmin();
        if (requestedUserId!=null && !canReadAll && !Objects.equals(requestedUserId,context.getUserId()))
            throw new ClientException(UsageReportingErrorCodeEnum.PERMISSION_DENIED);
        Long effectiveUserId = canReadAll ? requestedUserId : context.getUserId();
        if (requestedUserId!=null && canReadAll && !userTenantService.isUserJoinedTenant(requestedUserId,tenantId))
            throw new ClientException(UsageReportingErrorCodeEnum.FILTER_INVALID);
        if (apiKeyId!=null) {
            var key = apiKeyLookup.findKey(tenantId, apiKeyId).orElse(null);
            if (key==null || (!canReadAll && !Objects.equals(key.userId(),context.getUserId())) || (effectiveUserId!=null&&!Objects.equals(key.userId(),effectiveUserId)))
                throw new ClientException(UsageReportingErrorCodeEnum.FILTER_INVALID);
        }
        if (serviceId!=null && !modelCatalog.existsActiveService(tenantId, serviceId))
            throw new ClientException(UsageReportingErrorCodeEnum.FILTER_INVALID);
        Range range = resolveRange(granularity, from, to, exportType == UsageExportType.RAW, entitlement, dashboardMode);
        return new UsageReportFilter(tenantId,effectiveUserId,apiKeyId,serviceId,range.from,range.to,granularity,canReadAll);
    }

    private TenantPlanEntitlement resolveEntitlement(Long tenantId) {
        if (tenantAccess == null) {
            return null;
        }
        var snapshot = tenantAccess.requireActiveTenant(tenantId);
        return snapshot == null ? null : snapshot.entitlement();
    }

    private RoleEnum requireRole(UserContext context, Long tenantId) {
        if (context == null || context.getUserId() == null || tenantId == null) {
            throw new ClientException(UsageReportingErrorCodeEnum.PERMISSION_DENIED);
        }
        if (!userTenantService.isUserJoinedTenant(context.getUserId(), tenantId)) {
            if (context.getAuthType() == AuthTypeEnum.OPENAPI_KEY) {
                throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
            }
            throw new ClientException(UsageReportingErrorCodeEnum.PERMISSION_DENIED);
        }
        String current = userTenantService.getRoleByUserIdAndTenantId(context.getUserId(), tenantId);
        if (context.getRole() != null && !context.getRole().equals(current)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH);
        }
        try {
            return RoleEnum.valueOf(current);
        } catch (IllegalArgumentException | NullPointerException error) {
            throw new ClientException(UsageReportingErrorCodeEnum.PERMISSION_DENIED);
        }
    }

    public void checkBreakdown(UsageReportFilter filter, UsageBreakdownDimension dimension, int limit) {
        if (limit < 1 || limit > 100) throw new ClientException(UsageReportingErrorCodeEnum.FILTER_INVALID);
        if (dimension == UsageBreakdownDimension.MEMBER && !filter.canReadAll())
            throw new ClientException(UsageReportingErrorCodeEnum.PERMISSION_DENIED);
    }

    @Override public void check(Object[] args) {
        UsageReportFilter filter = args.length >= 6
                ? resolveFilter((UserContext) args[0], (Long) args[1], (UsageGranularity) args[2],
                        (LocalDateTime) args[3], (LocalDateTime) args[4], (Long) args[5],
                        args.length > 6 ? (Long) args[6] : null, args.length > 7 ? (Long) args[7] : null)
                : resolveFilter((UserContext) args[0], (Long) args[1], UsageGranularity.DAY, null, null, null, null, null);
        if (args.length == 11) checkBreakdown(filter, (UsageBreakdownDimension) args[8], (Integer) args[10]);
    }

    /**
     * 无状态 OpenAPI 请求中 {@code UserContext.role == null}，在缓存键中补充目标租户实时角色，
     * 避免同一用户在 ADMIN 与 MEMBER 之间切换时命中同一缓存身份段。
     * 仅将非成员映射为 {@code "NONE"} 保持 {@link #check(Object[])} 错误顺序，绝不吞掉基础设施异常。
     */
    @Override
    public void contributeParameters(List<Object> parameters, Object[] args) {
        if (args == null || args.length < 2
                || !(args[0] instanceof UserContext context)
                || context.getRole() != null
                || context.getUserId() == null
                || !(args[1] instanceof Long tenantId)) {
            return;
        }
        String resolvedRole = "NONE";
        if (userTenantService.isUserJoinedTenant(context.getUserId(), tenantId)) {
            String current = userTenantService.getRoleByUserIdAndTenantId(context.getUserId(), tenantId);
            if (current != null && !current.isBlank()) {
                resolvedRole = current;
            }
        }
        parameters.add(Map.of("resolvedRole", resolvedRole));
    }

    private Range resolveRange(UsageGranularity granularity, LocalDateTime from, LocalDateTime to,
                               boolean rawExport, TenantPlanEntitlement entitlement, boolean dashboardMode) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        if (to == null) to = switch (granularity) {
            case HOUR -> now.truncatedTo(ChronoUnit.HOURS).plusHours(1);
            case DAY -> now.toLocalDate().plusDays(1).atStartOfDay();
            case WEEK -> now.toLocalDate().with(TemporalAdjusters.next(DayOfWeek.MONDAY)).atStartOfDay();
            case MONTH -> now.toLocalDate().withDayOfMonth(1).plusMonths(1).atStartOfDay();
        };
        boolean defaultFrom = from == null;
        if (defaultFrom) from = switch (granularity) {
            case HOUR -> to.minusHours(24); case DAY -> to.minusDays(7);
            case WEEK -> to.minusWeeks(8); case MONTH -> to.minusMonths(6);
        };
        int globalMaxDays = properties.getMaxRangeDays();
        if (defaultFrom && entitlement != null && !dashboardMode) {
            int planMaxDays = Math.min(globalMaxDays, entitlement.usageMaxRangeDays());
            from = clampDefaultFromToPlanWindow(granularity, from, to, now, planMaxDays);
        }
        if (!from.isBefore(to)) {
            throw new ClientException(UsageReportingErrorCodeEnum.RANGE_INVALID);
        }
        Duration requestedRange = Duration.between(from, to);
        if (rawExport) {
            int maxRangeDays = properties.getRawExportMaxRangeDays();
            if (requestedRange.compareTo(Duration.ofDays(maxRangeDays)) > 0) {
                throw new ClientException("导出统计报表的天数范围不能超过 " + maxRangeDays + " 天",
                        UsageReportingErrorCodeEnum.EXPORT_INVALID);
            }
        }
        if (requestedRange.compareTo(Duration.ofDays(globalMaxDays)) > 0) {
            throw new ClientException(UsageReportingErrorCodeEnum.RANGE_INVALID);
        }
        if (entitlement != null && !dashboardMode) {
            int planMaxDays = Math.min(globalMaxDays, entitlement.usageMaxRangeDays());
            LocalDateTime earliestAllowed = now.toLocalDate().minusDays(planMaxDays).atStartOfDay();
            if (requestedRange.compareTo(Duration.ofDays(planMaxDays)) > 0 || from.isBefore(earliestAllowed)) {
                throw new ClientException("当前方案仅支持查询最近 " + planMaxDays + " 天内的用量统计，请调整范围或升级方案",
                        TenantPlanErrorCodeEnum.PLAN_USAGE_WINDOW_EXCEEDED);
            }
        }
        return new Range(from, to);
    }

    /** 省略 from 时将默认回溯起点收敛到当前套餐允许窗口内，避免标准版按月默认 6 个月直接触发越窗拦截。 */
    private LocalDateTime clampDefaultFromToPlanWindow(UsageGranularity granularity,
                                                       LocalDateTime candidateFrom,
                                                       LocalDateTime to,
                                                       LocalDateTime now,
                                                       int planMaxDays) {
        LocalDateTime earliestAllowed = now.toLocalDate().minusDays(planMaxDays).atStartOfDay();
        LocalDateTime minSpanFrom = to.minusDays(planMaxDays);
        LocalDateTime floor = earliestAllowed.isAfter(minSpanFrom) ? earliestAllowed : minSpanFrom;
        if (!candidateFrom.isBefore(floor)) {
            return candidateFrom;
        }
        LocalDateTime aligned = switch (granularity) {
            case MONTH -> floor.getDayOfMonth() == 1 && floor.toLocalTime().equals(LocalTime.MIDNIGHT)
                    ? floor
                    : floor.toLocalDate().withDayOfMonth(1).plusMonths(1).atStartOfDay();
            case WEEK -> floor.getDayOfWeek() == DayOfWeek.MONDAY && floor.toLocalTime().equals(LocalTime.MIDNIGHT)
                    ? floor
                    : floor.toLocalDate().with(TemporalAdjusters.next(DayOfWeek.MONDAY)).atStartOfDay();
            case DAY, HOUR -> floor;
        };
        return aligned.isBefore(to) ? aligned : floor;
    }
    private record Range(LocalDateTime from, LocalDateTime to) { }
}
