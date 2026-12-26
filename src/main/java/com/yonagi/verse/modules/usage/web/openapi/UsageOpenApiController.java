package com.yonagi.verse.modules.usage.web.openapi;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.usage.api.UsageBreakdownDimension;
import com.yonagi.verse.modules.usage.api.UsageBreakdownOrder;
import com.yonagi.verse.modules.usage.api.UsageGranularity;
import com.yonagi.verse.modules.usage.api.UsageReportingErrorCodeEnum;
import com.yonagi.verse.modules.usage.service.UsageReportService;
import com.yonagi.verse.modules.usage.web.dto.UsageBreakdownRespDTO;
import com.yonagi.verse.modules.usage.web.dto.UsageDashboardRespDTO;
import com.yonagi.verse.modules.usage.web.dto.UsageFilterOptionsRespDTO;
import com.yonagi.verse.modules.usage.web.dto.UsageReportRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 开放平台用量统计 JSON 报表控制器（第二批次接口 #6 ~ #10；不暴露二进制 XLSX 导出）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/tenants")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "verse.llm.usage-reporting", name = "enabled", havingValue = "true", matchIfMissing = true)
public class UsageOpenApiController {

    private final UsageReportService usageReportService;

    /** #6 查询工作台用量组合（今日汇总 + 近 24 小时 + 近 7 天）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.USAGE_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/usage/dashboard")
    public Result<UsageDashboardRespDTO> dashboard(
            @CurrentUser UserContext context,
            @PathVariable Long tenantId) {
        return Results.success(normalizeDashboard(usageReportService.dashboard(context, tenantId)));
    }

    /** #7 查询指定时间范围的用量汇总指标。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.USAGE_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/usage/overview")
    public Result<UsageReportRespDTO.UsageMetrics> overview(
            @CurrentUser UserContext context,
            @PathVariable Long tenantId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Long apiKeyId,
            @RequestParam(required = false) Long serviceId) {
        LocalDateTime parsedFrom = parseRangeTime(from);
        LocalDateTime parsedTo = parseRangeTime(to);
        UsageReportRespDTO report = usageReportService.query(
                context, tenantId, UsageGranularity.DAY, parsedFrom, parsedTo, userId, apiKeyId, serviceId);
        return Results.success(report == null ? null : copyMetrics(report.getTotal()));
    }

    /** #8 查询按小时、日、周或月聚合的时间序列用量。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.USAGE_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/usage/timeseries")
    public Result<UsageReportRespDTO> timeseries(
            @CurrentUser UserContext context,
            @PathVariable Long tenantId,
            @RequestParam(required = false, defaultValue = "day") String granularity,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Long apiKeyId,
            @RequestParam(required = false) Long serviceId) {
        UsageGranularity parsedGranularity = parseGranularity(granularity);
        LocalDateTime parsedFrom = parseRangeTime(from);
        LocalDateTime parsedTo = parseRangeTime(to);
        UsageReportRespDTO report = usageReportService.query(
                context, tenantId, parsedGranularity, parsedFrom, parsedTo, userId, apiKeyId, serviceId);
        return Results.success(normalizeReport(report));
    }

    /** #9 查询按模型、API Key 或成员维度的用量排行。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.USAGE_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/usage/breakdown")
    public Result<UsageBreakdownRespDTO> breakdown(
            @CurrentUser UserContext context,
            @PathVariable Long tenantId,
            @RequestParam(required = false, defaultValue = "day") String granularity,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Long apiKeyId,
            @RequestParam(required = false) Long serviceId,
            @RequestParam(required = false, defaultValue = "model") String dimension,
            @RequestParam(required = false, defaultValue = "totalTokens") String orderBy,
            @RequestParam(required = false, defaultValue = "10") int limit) {
        UsageGranularity parsedGranularity = parseGranularity(granularity);
        LocalDateTime parsedFrom = parseRangeTime(from);
        LocalDateTime parsedTo = parseRangeTime(to);
        UsageBreakdownDimension parsedDimension = parseDimension(dimension);
        UsageBreakdownOrder parsedOrder = parseOrder(orderBy);
        return Results.success(usageReportService.breakdown(
                context, tenantId, parsedGranularity, parsedFrom, parsedTo,
                userId, apiKeyId, serviceId, parsedDimension, parsedOrder, limit));
    }

    /** #10 查询当前用户在目标租户内可用的用量筛选项枚举。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.USAGE_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/{tenantId}/usage/filters")
    public Result<UsageFilterOptionsRespDTO> filters(
            @CurrentUser UserContext context,
            @PathVariable Long tenantId) {
        return Results.success(usageReportService.filterOptions(context, tenantId));
    }

    private LocalDateTime parseRangeTime(String raw) {
        try {
            return OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime(raw);
        } catch (IllegalArgumentException ex) {
            throw new ClientException(UsageReportingErrorCodeEnum.RANGE_INVALID);
        }
    }

    private UsageGranularity parseGranularity(String value) {
        try {
            return UsageGranularity.parse(value);
        } catch (IllegalArgumentException ex) {
            throw new ClientException(UsageReportingErrorCodeEnum.GRANULARITY_INVALID);
        }
    }

    private UsageBreakdownDimension parseDimension(String value) {
        try {
            return UsageBreakdownDimension.parse(value);
        } catch (IllegalArgumentException ex) {
            throw new ClientException(UsageReportingErrorCodeEnum.DIMENSION_INVALID);
        }
    }

    private UsageBreakdownOrder parseOrder(String value) {
        try {
            return UsageBreakdownOrder.parse(value);
        } catch (IllegalArgumentException ex) {
            throw new ClientException(UsageReportingErrorCodeEnum.FILTER_INVALID);
        }
    }

    /** 深拷贝并归一化仪表盘响应中的时间字段，绝不原地修改缓存对象。 */
    private UsageDashboardRespDTO normalizeDashboard(UsageDashboardRespDTO src) {
        if (src == null) {
            return null;
        }
        UsageDashboardRespDTO copy = new UsageDashboardRespDTO();
        copy.setToday(copyMetrics(src.getToday()));
        copy.setRecent24Hours(normalizeReport(src.getRecent24Hours()));
        copy.setRecent7Days(normalizeReport(src.getRecent7Days()));
        copy.setUpdatedAt(OpenApiTimestamps.normalizeIso(src.getUpdatedAt()));
        copy.setDataDelayMinutes(src.getDataDelayMinutes());
        return copy;
    }

    /** 深拷贝并归一化时间序列报表中的时间字段，绝不原地修改缓存对象。 */
    private UsageReportRespDTO normalizeReport(UsageReportRespDTO src) {
        if (src == null) {
            return null;
        }
        UsageReportRespDTO copy = new UsageReportRespDTO();
        copy.setGranularity(src.getGranularity());
        copy.setFrom(OpenApiTimestamps.normalizeIso(src.getFrom()));
        copy.setTo(OpenApiTimestamps.normalizeIso(src.getTo()));
        copy.setUpdatedAt(OpenApiTimestamps.normalizeIso(src.getUpdatedAt()));
        copy.setDataDelayMinutes(src.getDataDelayMinutes());
        copy.setTotal(copyMetrics(src.getTotal()));
        List<UsageReportRespDTO.UsagePoint> points = src.getPoints() == null
                ? List.of()
                : src.getPoints().stream().map(this::copyPoint).toList();
        copy.setPoints(points);
        return copy;
    }

    private UsageReportRespDTO.UsageMetrics copyMetrics(UsageReportRespDTO.UsageMetrics src) {
        if (src == null) {
            return null;
        }
        UsageReportRespDTO.UsageMetrics copy = new UsageReportRespDTO.UsageMetrics();
        copyMetricsFields(src, copy);
        return copy;
    }

    private UsageReportRespDTO.UsagePoint copyPoint(UsageReportRespDTO.UsagePoint src) {
        UsageReportRespDTO.UsagePoint copy = new UsageReportRespDTO.UsagePoint();
        copyMetricsFields(src, copy);
        copy.setBucket(OpenApiTimestamps.normalizeIso(src.getBucket()));
        return copy;
    }

    private void copyMetricsFields(UsageReportRespDTO.UsageMetrics src, UsageReportRespDTO.UsageMetrics target) {
        target.setInputTokens(src.getInputTokens());
        target.setOutputTokens(src.getOutputTokens());
        target.setTotalTokens(src.getTotalTokens());
        target.setRequestCount(src.getRequestCount());
        target.setEstimatedCostFen(src.getEstimatedCostFen());
        target.setExactUsageCount(src.getExactUsageCount());
        target.setEstimatedUsageCount(src.getEstimatedUsageCount());
        target.setUnknownUsageCount(src.getUnknownUsageCount());
        target.setCalculatedCount(src.getCalculatedCount());
        target.setUnpricedCount(src.getUnpricedCount());
        target.setUncalculableCount(src.getUncalculableCount());
        target.setNotChargeableCount(src.getNotChargeableCount());
    }
}
