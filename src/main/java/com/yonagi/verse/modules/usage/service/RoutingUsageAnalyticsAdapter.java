package com.yonagi.verse.modules.usage.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.usage.api.RoutingUsageAnalyticsPort;
import com.yonagi.verse.modules.usage.api.UsageGranularity;
import com.yonagi.verse.modules.usage.api.UsageReportingErrorCodeEnum;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageMapper;
import com.yonagi.verse.modules.usage.infra.projection.RoutingUsageProjection;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

/**
 * 智能路由效果分析用量端口实现（归属用量域，严格复用 {@link UsageReportAccessPolicy} 权限边界并叠加 90 天窗口硬上限）。
 */
@Service
@RequiredArgsConstructor
public class RoutingUsageAnalyticsAdapter implements RoutingUsageAnalyticsPort {

    /** 路由效果分析直查明细窗口硬上限（天）。 */
    public static final int MAX_ANALYTICS_RANGE_DAYS = 90;
    private static final int MODEL_RANK_LIMIT = 50;
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final UsageReportAccessPolicy reportAccess;
    private final TokenUsageMapper tokenUsageMapper;
    private final TenantAccessPort tenantAccess;

    @Override
    public RoutingUsageSummary summarize(UserContext context,
                                         Long tenantId,
                                         LocalDateTime from,
                                         LocalDateTime to,
                                         Long requestedUserId,
                                         Long apiKeyId,
                                         Long serviceId) {
        UsageReportFilter filter = reportAccess.resolveFilter(
                context, tenantId, UsageGranularity.DAY, from, to, requestedUserId, apiKeyId, serviceId);
        int planMaxDays = resolvePlanMaxDays(tenantId);
        int maxSupportedDays = Math.min(planMaxDays, MAX_ANALYTICS_RANGE_DAYS);

        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDateTime earliestAllowed = now.toLocalDate().minusDays(maxSupportedDays).atStartOfDay();
        Duration span = Duration.between(filter.from(), filter.to());
        if (span.compareTo(Duration.ofDays(maxSupportedDays)) > 0 || filter.from().isBefore(earliestAllowed)) {
            throw new ClientException("智能路由分析最多支持查询最近 " + maxSupportedDays + " 天内的数据",
                    UsageReportingErrorCodeEnum.RANGE_INVALID);
        }

        RoutingUsageProjection.OverviewRow rawOverview = tokenUsageMapper.selectRoutingAnalyticsOverview(
                filter.tenantId(), filter.userId(), filter.apiKeyId(), filter.serviceId(), filter.from(), filter.to());
        List<RoutingUsageProjection.StrategyRow> rawStrategies = tokenUsageMapper.selectRoutingAnalyticsStrategies(
                filter.tenantId(), filter.userId(), filter.apiKeyId(), filter.serviceId(), filter.from(), filter.to());
        List<RoutingUsageProjection.ModelRow> rawModels = tokenUsageMapper.selectRoutingAnalyticsModels(
                filter.tenantId(), filter.userId(), filter.apiKeyId(), filter.serviceId(), filter.from(), filter.to(),
                MODEL_RANK_LIMIT);
        List<RoutingUsageProjection.DailyRow> rawDaily = tokenUsageMapper.selectRoutingAnalyticsDaily(
                filter.tenantId(), filter.userId(), filter.apiKeyId(), filter.serviceId(), filter.from(), filter.to());

        int windowDays = Math.max(1, (int) ChronoUnit.DAYS.between(
                filter.from().toLocalDate(), filter.to().minusNanos(1).toLocalDate()) + 1);

        return new RoutingUsageSummary(
                filter.tenantId(),
                filter.canReadAll(),
                filter.userId(),
                filter.apiKeyId(),
                filter.serviceId(),
                filter.from(),
                filter.to(),
                windowDays,
                maxSupportedDays,
                toOverview(rawOverview),
                rawStrategies == null ? List.of() : rawStrategies.stream().map(this::toStrategy).toList(),
                rawModels == null ? List.of() : rawModels.stream().map(this::toModel).toList(),
                rawDaily == null ? List.of() : rawDaily.stream().map(this::toDaily).toList());
    }

    private int resolvePlanMaxDays(Long tenantId) {
        var snapshot = tenantAccess.requireActiveTenant(tenantId);
        if (snapshot == null || snapshot.entitlement() == null) {
            return MAX_ANALYTICS_RANGE_DAYS;
        }
        return Math.max(1, snapshot.entitlement().usageMaxRangeDays());
    }

    private Overview toOverview(RoutingUsageProjection.OverviewRow row) {
        if (row == null) {
            return Overview.EMPTY;
        }
        return new Overview(
                n(row.getTotalApiRequests()),
                n(row.getRoutedRequests()),
                n(row.getRoutedSuccessRequests()),
                n(row.getRoutedFailedRequests()),
                n(row.getRoutedInputTokens()),
                n(row.getRoutedOutputTokens()),
                n(row.getRoutedTotalTokens()),
                d(row.getRoutedActualCostFen()),
                n(row.getPricedRoutedRequests()),
                n(row.getUnpricedRoutedRequests()),
                n(row.getPricedTokenRoutedRequests()),
                n(row.getPricedTokenInputTokens()),
                n(row.getPricedTokenCachedInputTokens()),
                n(row.getPricedTokenOutputTokens()),
                d(row.getPricedTokenActualCostFen()));
    }

    private StrategyRow toStrategy(RoutingUsageProjection.StrategyRow row) {
        return new StrategyRow(
                Objects.requireNonNullElse(row.getStrategy(), "UNKNOWN"),
                n(row.getRequestCount()),
                n(row.getTotalTokens()),
                d(row.getActualCostFen()));
    }

    private ModelRow toModel(RoutingUsageProjection.ModelRow row) {
        return new ModelRow(
                row.getServiceId(),
                Objects.requireNonNullElse(row.getModel(), ""),
                n(row.getRequestCount()),
                n(row.getTotalTokens()),
                d(row.getActualCostFen()));
    }

    private DailyRow toDaily(RoutingUsageProjection.DailyRow row) {
        return new DailyRow(
                row.getDay(),
                n(row.getTotalApiRequests()),
                n(row.getRoutedRequests()),
                d(row.getRoutedActualCostFen()),
                n(row.getPricedTokenInputTokens()),
                n(row.getPricedTokenCachedInputTokens()),
                n(row.getPricedTokenOutputTokens()),
                d(row.getPricedTokenActualCostFen()));
    }

    private static long n(Long value) {
        return value == null ? 0L : value;
    }

    private static BigDecimal d(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
