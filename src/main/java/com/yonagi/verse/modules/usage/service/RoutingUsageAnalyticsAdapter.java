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
import java.util.Locale;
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
    private static final int ROUTE_ALIAS_LIMIT = 50;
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
        return summarize(context, tenantId, from, to, requestedUserId, apiKeyId, serviceId, null);
    }

    @Override
    public RoutingUsageSummary summarize(UserContext context,
                                         Long tenantId,
                                         LocalDateTime from,
                                         LocalDateTime to,
                                         Long requestedUserId,
                                         Long apiKeyId,
                                         Long serviceId,
                                         String routeAlias) {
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

        String normalizedAlias = normalizeAliasFilter(routeAlias);

        // 按日聚合最多 90 行且包含全部可加总览列，单次扫描即可在内存上卷 Overview；无路由流量时短路后续重查询。
        List<RoutingUsageProjection.DailyRow> rawDaily = tokenUsageMapper.selectRoutingAnalyticsDaily(
                filter.tenantId(), filter.userId(), filter.apiKeyId(), filter.serviceId(),
                normalizedAlias, filter.from(), filter.to());
        Overview overview = rollupOverview(rawDaily);

        List<RoutingUsageProjection.StrategyRow> rawStrategies = List.of();
        List<RoutingUsageProjection.ModelRow> rawModels = List.of();
        List<RoutingUsageProjection.RouteAliasRow> rawAliases = List.of();
        if (overview.routedRequests() > 0L) {
            rawStrategies = tokenUsageMapper.selectRoutingAnalyticsStrategies(
                    filter.tenantId(), filter.userId(), filter.apiKeyId(), filter.serviceId(),
                    normalizedAlias, filter.from(), filter.to());
            rawModels = tokenUsageMapper.selectRoutingAnalyticsModels(
                    filter.tenantId(), filter.userId(), filter.apiKeyId(), filter.serviceId(),
                    normalizedAlias, filter.from(), filter.to(), MODEL_RANK_LIMIT);
        }
        // 未指定别名且无任何路由流量时跳过别名分布查询；指定别名下钻时只要窗口内存在 API 流量即拉取全量别名列表供切换。
        if (overview.routedRequests() > 0L || (normalizedAlias != null && overview.totalApiRequests() > 0L)) {
            rawAliases = tokenUsageMapper.selectRoutingAnalyticsAliases(
                    filter.tenantId(), filter.userId(), filter.apiKeyId(), filter.serviceId(),
                    filter.from(), filter.to(), ROUTE_ALIAS_LIMIT);
        }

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
                overview,
                rawStrategies == null ? List.of() : rawStrategies.stream().map(this::toStrategy).toList(),
                rawModels == null ? List.of() : rawModels.stream().map(this::toModel).toList(),
                rawDaily == null ? List.of() : rawDaily.stream().map(this::toDaily).toList(),
                rawAliases == null ? List.of() : rawAliases.stream().map(this::toRouteAlias).toList());
    }

    private String normalizeAliasFilter(String routeAlias) {
        if (routeAlias == null || routeAlias.isBlank()) {
            return null;
        }
        String normalized = routeAlias.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > 64) {
            throw new ClientException("路由别名筛选参数长度不能超过 64 个字符",
                    UsageReportingErrorCodeEnum.RANGE_INVALID);
        }
        return normalized;
    }

    private int resolvePlanMaxDays(Long tenantId) {
        var snapshot = tenantAccess.requireActiveTenant(tenantId);
        if (snapshot == null || snapshot.entitlement() == null) {
            return MAX_ANALYTICS_RANGE_DAYS;
        }
        return Math.max(1, snapshot.entitlement().usageMaxRangeDays());
    }

    private Overview rollupOverview(List<RoutingUsageProjection.DailyRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return Overview.EMPTY;
        }
        long totalApiRequests = 0L;
        long routedRequests = 0L;
        long routedSuccessRequests = 0L;
        long routedFailedRequests = 0L;
        long routedInputTokens = 0L;
        long routedOutputTokens = 0L;
        long routedTotalTokens = 0L;
        BigDecimal routedActualCostFen = BigDecimal.ZERO;
        long pricedRoutedRequests = 0L;
        long unpricedRoutedRequests = 0L;
        long pricedTokenRoutedRequests = 0L;
        long pricedTokenInputTokens = 0L;
        long pricedTokenCachedInputTokens = 0L;
        long pricedTokenOutputTokens = 0L;
        BigDecimal pricedTokenActualCostFen = BigDecimal.ZERO;

        for (RoutingUsageProjection.DailyRow row : rows) {
            if (row == null) {
                continue;
            }
            totalApiRequests += n(row.getTotalApiRequests());
            routedRequests += n(row.getRoutedRequests());
            routedSuccessRequests += n(row.getRoutedSuccessRequests());
            routedFailedRequests += n(row.getRoutedFailedRequests());
            routedInputTokens += n(row.getRoutedInputTokens());
            routedOutputTokens += n(row.getRoutedOutputTokens());
            routedTotalTokens += n(row.getRoutedTotalTokens());
            routedActualCostFen = routedActualCostFen.add(d(row.getRoutedActualCostFen()));
            pricedRoutedRequests += n(row.getPricedRoutedRequests());
            unpricedRoutedRequests += n(row.getUnpricedRoutedRequests());
            pricedTokenRoutedRequests += n(row.getPricedTokenRoutedRequests());
            pricedTokenInputTokens += n(row.getPricedTokenInputTokens());
            pricedTokenCachedInputTokens += n(row.getPricedTokenCachedInputTokens());
            pricedTokenOutputTokens += n(row.getPricedTokenOutputTokens());
            pricedTokenActualCostFen = pricedTokenActualCostFen.add(d(row.getPricedTokenActualCostFen()));
        }
        return new Overview(
                totalApiRequests,
                routedRequests,
                routedSuccessRequests,
                routedFailedRequests,
                routedInputTokens,
                routedOutputTokens,
                routedTotalTokens,
                routedActualCostFen,
                pricedRoutedRequests,
                unpricedRoutedRequests,
                pricedTokenRoutedRequests,
                pricedTokenInputTokens,
                pricedTokenCachedInputTokens,
                pricedTokenOutputTokens,
                pricedTokenActualCostFen);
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

    private RouteAliasRow toRouteAlias(RoutingUsageProjection.RouteAliasRow row) {
        return new RouteAliasRow(
                Objects.requireNonNullElse(row.getRouteAlias(), ""),
                n(row.getRequestCount()),
                n(row.getTotalTokens()),
                d(row.getActualCostFen()),
                n(row.getPricedTokenRoutedRequests()),
                n(row.getPricedTokenInputTokens()),
                n(row.getPricedTokenCachedInputTokens()),
                n(row.getPricedTokenOutputTokens()),
                d(row.getPricedTokenActualCostFen()));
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
