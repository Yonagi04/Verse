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
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.usage.api.UsageModelCatalogPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import java.time.*;
import java.time.temporal.*;
import java.util.Objects;

/** 报表授权与过滤条件的权威实现，不依赖结果缓存或报表 Service。 */
@Component
@RequiredArgsConstructor
public class UsageReportAccessPolicy implements QueryAccessPolicy {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private final TenantMembershipPort userTenantService;
    private final UsageReportingProperties properties;
    private final ApiKeyLookupPort apiKeyLookup;
    private final UsageModelCatalogPort modelCatalog;

    public UsageReportFilter resolveFilter(UserContext context, Long tenantId, UsageGranularity granularity,
        LocalDateTime from, LocalDateTime to, Long requestedUserId, Long apiKeyId, Long serviceId) {
        return resolveFilter(context, tenantId, granularity, from, to, requestedUserId, apiKeyId, serviceId, false);
    }

    public UsageReportFilter resolveExportFilter(UserContext context, Long tenantId, UsageGranularity granularity,
        LocalDateTime from, LocalDateTime to, Long requestedUserId, Long apiKeyId, Long serviceId, UsageExportType type) {
        return resolveFilter(context, tenantId, granularity, from, to, requestedUserId, apiKeyId, serviceId,
                type == UsageExportType.RAW);
    }

    private UsageReportFilter resolveFilter(UserContext context, Long tenantId, UsageGranularity granularity,
        LocalDateTime from, LocalDateTime to, Long requestedUserId, Long apiKeyId, Long serviceId, boolean rawExport) {
        RoleEnum role = requireRole(context, tenantId);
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
        Range range = resolveRange(granularity, from, to, rawExport);
        return new UsageReportFilter(tenantId,effectiveUserId,apiKeyId,serviceId,range.from,range.to,granularity,canReadAll);
    }

    private RoleEnum requireRole(UserContext context, Long tenantId) {
        if (context == null || context.getUserId() == null || tenantId == null
                || !userTenantService.isUserJoinedTenant(context.getUserId(), tenantId))
            throw new ClientException(UsageReportingErrorCodeEnum.PERMISSION_DENIED);
        String current = userTenantService.getRoleByUserIdAndTenantId(context.getUserId(), tenantId);
        if (context.getRole() != null && !context.getRole().equals(current))
            throw new ClientException(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH);
        try { return RoleEnum.valueOf(current); }
        catch (IllegalArgumentException | NullPointerException error) {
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

    private Range resolveRange(UsageGranularity granularity, LocalDateTime from, LocalDateTime to, boolean rawExport) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        if (to == null) to = switch (granularity) {
            case HOUR -> now.truncatedTo(ChronoUnit.HOURS).plusHours(1);
            case DAY -> now.toLocalDate().plusDays(1).atStartOfDay();
            case WEEK -> now.toLocalDate().with(TemporalAdjusters.next(DayOfWeek.MONDAY)).atStartOfDay();
            case MONTH -> now.toLocalDate().withDayOfMonth(1).plusMonths(1).atStartOfDay();
        };
        if (from == null) from = switch (granularity) {
            case HOUR -> to.minusHours(24); case DAY -> to.minusDays(7);
            case WEEK -> to.minusWeeks(8); case MONTH -> to.minusMonths(6);
        };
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
        if (requestedRange.toDays() > properties.getMaxRangeDays()) {
            throw new ClientException(UsageReportingErrorCodeEnum.RANGE_INVALID);
        }
        return new Range(from, to);
    }
    private record Range(LocalDateTime from, LocalDateTime to) { }
}
