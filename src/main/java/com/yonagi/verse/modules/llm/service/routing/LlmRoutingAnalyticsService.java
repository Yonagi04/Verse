package com.yonagi.verse.modules.llm.service.routing;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfile;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceRouteProfileDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmAuditLogMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRoutePolicyMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceRouteProfileMapper;
import com.yonagi.verse.modules.llm.service.LlmMetadataService;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteAnalyticsRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import com.yonagi.verse.modules.usage.api.RoutingUsageAnalyticsPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 智能模型路由效果与参考旗舰省费分析服务。
 *
 * <p>严格沿用 {@code modules.llm -> modules.usage.api} 单向依赖：用量数据由 {@link RoutingUsageAnalyticsPort}
 * 提供（已对齐对账调整与成员权限边界），审计数据按套餐 {@code auditRetentionDays} 裁剪并同步带入
 * {@code effectiveUserId}，参考省费统一基于活跃定价版本的固定 {@code BASE} 单价计算。</p>
 */
@Service
@RequiredArgsConstructor
public class LlmRoutingAnalyticsService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String CURRENCY_CNY = "CNY";
    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000L);
    private static final double EPSILON = 1.0E-9D;

    private final TenantAccessPort tenantAccess;
    private final RoutingUsageAnalyticsPort usageAnalyticsPort;
    private final LlmAuditLogMapper auditLogMapper;
    private final LlmServiceMapper serviceMapper;
    private final LlmServiceCapabilityMapper capabilityMapper;
    private final LlmServiceRouteProfileMapper routeProfileMapper;
    private final LlmMetadataService metadataService;
    private final PricingResolver pricingResolver;
    private final ModelCapabilityProfileResolver profileResolver;
    private LlmRoutePolicyMapper routePolicyMapper;

    /** 可选注入路由策略 Mapper，用于按路由别名补全自定义路由组展示名与启停状态（兼容既有 9 参单测构造器）。 */
    @Autowired(required = false)
    public void setRoutePolicyMapper(LlmRoutePolicyMapper routePolicyMapper) {
        this.routePolicyMapper = routePolicyMapper;
    }

    /**
     * 查询当前租户指定时间窗内的智能路由效果与参考旗舰省费分析。
     */
    public LlmRouteAnalyticsRespDTO getAnalytics(UserContext context,
                                                 Long tenantId,
                                                 LocalDateTime from,
                                                 LocalDateTime to,
                                                 Long requestedUserId,
                                                 Long apiKeyId,
                                                 Long serviceId) {
        return getAnalytics(context, tenantId, from, to, requestedUserId, apiKeyId, serviceId, null);
    }

    /**
     * 查询当前租户指定时间窗内的智能路由效果与参考旗舰省费分析，支持按请求路由别名精确下钻。
     */
    public LlmRouteAnalyticsRespDTO getAnalytics(UserContext context,
                                                 Long tenantId,
                                                 LocalDateTime from,
                                                 LocalDateTime to,
                                                 Long requestedUserId,
                                                 Long apiKeyId,
                                                 Long serviceId,
                                                 String routeAlias) {
        TenantSnapshot tenant = tenantAccess.requireMember(context.getUserId(), tenantId);
        if (!tenant.entitlement().smartRoutingEnabled()) {
            return unentitledResponse(tenant);
        }

        String normalizedAlias = routeAlias == null || routeAlias.isBlank()
                ? null : routeAlias.trim().toLowerCase(Locale.ROOT);
        RoutingUsageAnalyticsPort.RoutingUsageSummary usage = normalizedAlias == null
                ? usageAnalyticsPort.summarize(context, tenantId, from, to, requestedUserId, apiKeyId, serviceId)
                : usageAnalyticsPort.summarize(context, tenantId, from, to, requestedUserId, apiKeyId, serviceId, normalizedAlias);

        BaselineFlagship baseline = resolveBaselineFlagship(tenantId);
        AuditBundle auditBundle = loadAuditMetrics(tenant, usage, normalizedAlias);
        Map<Long, LlmServiceDO> serviceById = loadTenantServiceLookup(tenantId, usage.models());
        Map<String, LlmRoutePolicyDO> policyByAlias = loadTenantPoliciesLookup(tenantId, usage.routeAliases());

        LlmRouteAnalyticsRespDTO dto = new LlmRouteAnalyticsRespDTO();
        dto.setEntitled(true);
        dto.setCanReadAll(usage.canReadAll());
        dto.setFrom(usage.from().toString());
        dto.setTo(usage.to().toString());
        dto.setWindowDays(usage.windowDays());
        dto.setMaxSupportedDays(usage.maxSupportedDays());
        dto.setSelectedRouteAlias(normalizedAlias);
        dto.setSummary(buildSummary(usage.overview()));
        dto.setSavings(buildSavings(usage.overview(), baseline));
        dto.setAuditMetrics(auditBundle.metrics());
        dto.setRouteAliasDistribution(buildRouteAliases(usage.routeAliases(), policyByAlias, baseline));
        dto.setStrategyDistribution(buildStrategies(usage.strategies(), usage.overview().routedRequests()));
        dto.setRoutedModels(buildModels(usage.models(), usage.overview().routedRequests(), serviceById));
        dto.setDailyTrend(buildDailyTrend(usage.from(), usage.to(), usage.dailyRows(), baseline));
        return dto;
    }

    private LlmRouteAnalyticsRespDTO unentitledResponse(TenantSnapshot tenant) {
        LlmRouteAnalyticsRespDTO dto = new LlmRouteAnalyticsRespDTO();
        dto.setEntitled(false);
        dto.setCanReadAll(false);
        dto.setWindowDays(0);
        dto.setMaxSupportedDays(Math.min(tenant.entitlement().usageMaxRangeDays(), 90));
        dto.setRouteAliasDistribution(List.of());
        dto.setStrategyDistribution(List.of());
        dto.setRoutedModels(List.of());
        dto.setDailyTrend(List.of());
        return dto;
    }

    private LlmRouteAnalyticsRespDTO.Summary buildSummary(RoutingUsageAnalyticsPort.Overview overview) {
        LlmRouteAnalyticsRespDTO.Summary s = new LlmRouteAnalyticsRespDTO.Summary();
        s.setTotalApiRequests(overview.totalApiRequests());
        s.setRoutedRequests(overview.routedRequests());
        s.setAutoRatio(ratioString(overview.routedRequests(), overview.totalApiRequests()));
        s.setRoutedSuccessRequests(overview.routedSuccessRequests());
        s.setRoutedFailedRequests(overview.routedFailedRequests());
        s.setRoutedInputTokens(overview.routedInputTokens());
        s.setRoutedOutputTokens(overview.routedOutputTokens());
        s.setRoutedTotalTokens(overview.routedTotalTokens());
        s.setRoutedActualCostFen(formatFen(overview.routedActualCostFen()));
        s.setPricedRoutedRequests(overview.pricedRoutedRequests());
        s.setUnpricedRoutedRequests(overview.unpricedRoutedRequests());
        return s;
    }

    private LlmRouteAnalyticsRespDTO.Savings buildSavings(RoutingUsageAnalyticsPort.Overview overview,
                                                          BaselineFlagship baseline) {
        LlmRouteAnalyticsRespDTO.Savings s = new LlmRouteAnalyticsRespDTO.Savings();
        s.setPricedTokenRequests(overview.pricedTokenRoutedRequests());
        if (baseline == null) {
            s.setAvailable(false);
            s.setUnavailableReason("NO_PRICED_BASELINE");
            s.setMethodologyNote("当前租户尚未为支持对话的模型配置人民币 Token 计费定价，配置后即可自动测算参考省费。");
            return s;
        }
        s.setBaselineServiceId(baseline.service().getServiceId());
        s.setBaselineModelAlias(baseline.service().getName());
        s.setBaselineProvider(baseline.service().getProvider());
        s.setMethodologyNote("按当前租户最高能力档参考旗舰模型「" + baseline.service().getName()
                + "」的固定基准（BASE）单价折算窗口内已计费 Token 路由调用的反事实费用，与实付对账费用对比得出（负值代表智能路由主动升档至更强模型的增量投入）。");
        if (overview.pricedTokenRoutedRequests() <= 0L) {
            s.setAvailable(false);
            s.setUnavailableReason("NO_ROUTED_TOKEN_USAGE");
            return s;
        }
        BigDecimal baselineCost = computeCounterfactualCostFen(
                overview.pricedTokenInputTokens(),
                overview.pricedTokenCachedInputTokens(),
                overview.pricedTokenOutputTokens(),
                baseline.basePricing());
        BigDecimal actualCost = safeDecimal(overview.pricedTokenActualCostFen());
        BigDecimal savingsFen = baselineCost.subtract(actualCost);
        s.setAvailable(true);
        s.setBaselineEstimatedCostFen(formatFen(baselineCost));
        s.setActualPricedTokenCostFen(formatFen(actualCost));
        s.setEstimatedSavingsFen(formatFen(savingsFen));
        s.setSavingsRate(baselineCost.signum() > 0
                ? savingsFen.divide(baselineCost, 6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                : "0");
        return s;
    }

    private AuditBundle loadAuditMetrics(TenantSnapshot tenant,
                                         RoutingUsageAnalyticsPort.RoutingUsageSummary usage,
                                         String routeAlias) {
        boolean auditEnabled = Integer.valueOf(1).equals(tenant.auditEnabled())
                && tenant.entitlement().auditEnabled();
        int retentionDays = Math.max(0, tenant.entitlement().auditRetentionDays());
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDateTime retentionFloor = now.toLocalDate().minusDays(retentionDays).atStartOfDay();
        LocalDateTime auditFrom = usage.from().isBefore(retentionFloor) ? retentionFloor : usage.from();
        boolean clipped = auditFrom.isAfter(usage.from());

        LlmRouteAnalyticsRespDTO.AuditMetrics metrics = new LlmRouteAnalyticsRespDTO.AuditMetrics();
        metrics.setAuditEnabled(auditEnabled);
        metrics.setAuditRetentionDays(retentionDays);
        metrics.setAuditWindowClipped(clipped);

        if (retentionDays <= 0 || !auditFrom.isBefore(usage.to())) {
            metrics.setAuditSampleCount(0L);
            metrics.setComplexityDistribution(List.of());
            return new AuditBundle(metrics);
        }

        // 单次扫描按复杂度档位聚合（最多 5 行），同步带回非空耗时总和/计数/最大值以消除二次扫描。
        List<LlmAuditLogMapper.RoutingComplexityRow> rows = routeAlias == null
                ? auditLogMapper.selectRoutingAuditComplexityDistribution(
                        usage.tenantId(), usage.effectiveUserId(), usage.apiKeyId(), usage.serviceId(),
                        auditFrom, usage.to())
                : auditLogMapper.selectRoutingAuditComplexityDistributionByAlias(
                        usage.tenantId(), usage.effectiveUserId(), usage.apiKeyId(), usage.serviceId(),
                        routeAlias, auditFrom, usage.to());

        long sampleCount = 0L;
        long latencySumMs = 0L;
        long latencySampleCount = 0L;
        Integer maxLatencyMs = null;
        if (rows != null) {
            for (LlmAuditLogMapper.RoutingComplexityRow row : rows) {
                if (row == null) {
                    continue;
                }
                long count = row.getRequestCount() == null ? 0L : row.getRequestCount();
                sampleCount += count;
                long latCount = row.getLatencySampleCount() == null ? 0L : row.getLatencySampleCount();
                if (latCount > 0L) {
                    latencySampleCount += latCount;
                    latencySumMs += row.getLatencySumMs() == null ? 0L : row.getLatencySumMs();
                }
                if (row.getMaxLatencyMs() != null
                        && (maxLatencyMs == null || row.getMaxLatencyMs() > maxLatencyMs)) {
                    maxLatencyMs = row.getMaxLatencyMs();
                }
            }
        }
        metrics.setAuditSampleCount(sampleCount);
        metrics.setAvgRouteLatencyMs(latencySampleCount > 0L
                ? BigDecimal.valueOf(latencySumMs)
                .divide(BigDecimal.valueOf(latencySampleCount), 2, RoundingMode.HALF_UP)
                .doubleValue()
                : null);
        metrics.setMaxRouteLatencyMs(sampleCount > 0L ? maxLatencyMs : null);

        List<LlmRouteAnalyticsRespDTO.ComplexityStatItem> dist = new ArrayList<>();
        if (rows != null) {
            for (LlmAuditLogMapper.RoutingComplexityRow row : rows) {
                if (row == null) {
                    continue;
                }
                LlmRouteAnalyticsRespDTO.ComplexityStatItem item = new LlmRouteAnalyticsRespDTO.ComplexityStatItem();
                item.setComplexityTier(row.getComplexityTier());
                long count = row.getRequestCount() == null ? 0L : row.getRequestCount();
                item.setRequestCount(count);
                item.setRatio(ratioString(count, sampleCount));
                dist.add(item);
            }
        }
        metrics.setComplexityDistribution(dist);
        return new AuditBundle(metrics);
    }

    private List<LlmRouteAnalyticsRespDTO.RouteAliasStatItem> buildRouteAliases(
            List<RoutingUsageAnalyticsPort.RouteAliasRow> rows,
            Map<String, LlmRoutePolicyDO> policyByAlias,
            BaselineFlagship baseline) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        long totalAllRouted = 0L;
        for (RoutingUsageAnalyticsPort.RouteAliasRow row : rows) {
            totalAllRouted += Math.max(0L, row.requestCount());
        }
        List<LlmRouteAnalyticsRespDTO.RouteAliasStatItem> items = new ArrayList<>(rows.size());
        for (RoutingUsageAnalyticsPort.RouteAliasRow row : rows) {
            String alias = row.routeAlias() == null ? "" : row.routeAlias().trim().toLowerCase(Locale.ROOT);
            LlmRouteAnalyticsRespDTO.RouteAliasStatItem item = new LlmRouteAnalyticsRespDTO.RouteAliasStatItem();
            item.setRouteAlias(alias);
            if (RouteAliasResolver.isBuiltinAlias(alias)) {
                item.setGroupStatus("DEFAULT");
                item.setDisplayName(builtinAliasLabel(alias));
            } else {
                LlmRoutePolicyDO policy = policyByAlias.get(alias);
                if (policy == null) {
                    item.setGroupStatus("DELETED");
                    item.setDisplayName(alias);
                } else {
                    item.setGroupStatus(Integer.valueOf(1).equals(policy.getEnabled()) ? "ACTIVE" : "DISABLED");
                    String name = policy.getDisplayName();
                    item.setDisplayName(name != null && !name.isBlank() ? name.trim() : alias);
                }
            }
            item.setRequestCount(row.requestCount());
            item.setRatio(ratioString(row.requestCount(), totalAllRouted));
            item.setTotalTokens(row.totalTokens());
            item.setActualCostFen(formatFen(row.actualCostFen()));
            if (baseline != null && row.pricedTokenRoutedRequests() > 0L) {
                BigDecimal aliasBaseline = computeCounterfactualCostFen(
                        row.pricedTokenInputTokens(),
                        row.pricedTokenCachedInputTokens(),
                        row.pricedTokenOutputTokens(),
                        baseline.basePricing());
                BigDecimal aliasActual = safeDecimal(row.pricedTokenActualCostFen());
                BigDecimal aliasSavings = aliasBaseline.subtract(aliasActual);
                item.setEstimatedSavingsFen(formatFen(aliasSavings));
                item.setSavingsRate(aliasBaseline.signum() > 0
                        ? aliasSavings.divide(aliasBaseline, 6, RoundingMode.HALF_UP)
                        .stripTrailingZeros().toPlainString()
                        : "0");
            }
            items.add(item);
        }
        return items;
    }

    private Map<String, LlmRoutePolicyDO> loadTenantPoliciesLookup(
            Long tenantId, List<RoutingUsageAnalyticsPort.RouteAliasRow> aliasRows) {
        if (routePolicyMapper == null || aliasRows == null || aliasRows.isEmpty()) {
            return Map.of();
        }
        List<LlmRoutePolicyDO> rows = routePolicyMapper.selectList(
                Wrappers.lambdaQuery(LlmRoutePolicyDO.class)
                        .eq(LlmRoutePolicyDO::getTenantId, tenantId));
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<String, LlmRoutePolicyDO> lookup = new HashMap<>(rows.size());
        for (LlmRoutePolicyDO row : rows) {
            if (row.getRouteAlias() != null) {
                lookup.put(row.getRouteAlias().trim().toLowerCase(Locale.ROOT), row);
            }
        }
        return lookup;
    }

    private static String builtinAliasLabel(String alias) {
        return switch (alias) {
            case "auto" -> "默认路由组";
            case "auto:balanced" -> "默认 · 均衡";
            case "auto:cost" -> "默认 · 成本优先";
            case "auto:quality" -> "默认 · 质量优先";
            case "auto:speed" -> "默认 · 极速优先";
            default -> alias;
        };
    }

    private List<LlmRouteAnalyticsRespDTO.StrategyStatItem> buildStrategies(
            List<RoutingUsageAnalyticsPort.StrategyRow> rows, long totalRouted) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<LlmRouteAnalyticsRespDTO.StrategyStatItem> items = new ArrayList<>(rows.size());
        for (RoutingUsageAnalyticsPort.StrategyRow row : rows) {
            LlmRouteAnalyticsRespDTO.StrategyStatItem item = new LlmRouteAnalyticsRespDTO.StrategyStatItem();
            item.setStrategy(row.strategy());
            item.setRequestCount(row.requestCount());
            item.setRatio(ratioString(row.requestCount(), totalRouted));
            item.setTotalTokens(row.totalTokens());
            item.setActualCostFen(formatFen(row.actualCostFen()));
            items.add(item);
        }
        return items;
    }

    private List<LlmRouteAnalyticsRespDTO.RoutedModelStatItem> buildModels(
            List<RoutingUsageAnalyticsPort.ModelRow> rows,
            long totalRouted,
            Map<Long, LlmServiceDO> serviceById) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<LlmRouteAnalyticsRespDTO.RoutedModelStatItem> items = new ArrayList<>(rows.size());
        for (RoutingUsageAnalyticsPort.ModelRow row : rows) {
            LlmServiceDO service = row.serviceId() == null ? null : serviceById.get(row.serviceId());
            LlmRouteAnalyticsRespDTO.RoutedModelStatItem item = new LlmRouteAnalyticsRespDTO.RoutedModelStatItem();
            item.setServiceId(row.serviceId());
            String alias = service != null && service.getName() != null && !service.getName().isBlank()
                    ? service.getName()
                    : (row.model() != null && !row.model().isBlank() ? row.model() : "服务 " + row.serviceId());
            item.setModelAlias(alias);
            item.setProvider(service == null ? null : service.getProvider());
            item.setRequestCount(row.requestCount());
            item.setRatio(ratioString(row.requestCount(), totalRouted));
            item.setTotalTokens(row.totalTokens());
            item.setActualCostFen(formatFen(row.actualCostFen()));
            items.add(item);
        }
        return items;
    }

    private List<LlmRouteAnalyticsRespDTO.DailyTrendItem> buildDailyTrend(
            LocalDateTime from,
            LocalDateTime to,
            List<RoutingUsageAnalyticsPort.DailyRow> rows,
            BaselineFlagship baseline) {
        Map<String, RoutingUsageAnalyticsPort.DailyRow> byDay = new HashMap<>();
        if (rows != null) {
            for (RoutingUsageAnalyticsPort.DailyRow row : rows) {
                if (row.day() != null) {
                    byDay.put(row.day(), row);
                }
            }
        }
        LocalDate start = from.toLocalDate();
        LocalDate endExclusive = to.minusNanos(1).toLocalDate().plusDays(1);
        List<LlmRouteAnalyticsRespDTO.DailyTrendItem> items = new ArrayList<>();
        for (LocalDate cursor = start; cursor.isBefore(endExclusive); cursor = cursor.plusDays(1)) {
            String key = cursor.toString();
            RoutingUsageAnalyticsPort.DailyRow row = byDay.get(key);
            LlmRouteAnalyticsRespDTO.DailyTrendItem item = new LlmRouteAnalyticsRespDTO.DailyTrendItem();
            item.setDate(key);
            item.setTotalApiRequests(row == null ? 0L : row.totalApiRequests());
            item.setRoutedRequests(row == null ? 0L : row.routedRequests());
            item.setRoutedActualCostFen(formatFen(row == null ? BigDecimal.ZERO : row.routedActualCostFen()));
            if (baseline != null) {
                if (row == null || (row.pricedTokenInputTokens() == 0L && row.pricedTokenOutputTokens() == 0L
                        && safeDecimal(row.pricedTokenActualCostFen()).signum() == 0)) {
                    item.setBaselineEstimatedCostFen("0");
                    item.setEstimatedSavingsFen("0");
                } else {
                    BigDecimal dayBaseline = computeCounterfactualCostFen(
                            row.pricedTokenInputTokens(),
                            row.pricedTokenCachedInputTokens(),
                            row.pricedTokenOutputTokens(),
                            baseline.basePricing());
                    BigDecimal daySavings = dayBaseline.subtract(safeDecimal(row.pricedTokenActualCostFen()));
                    item.setBaselineEstimatedCostFen(formatFen(dayBaseline));
                    item.setEstimatedSavingsFen(formatFen(daySavings));
                }
            }
            items.add(item);
        }
        return items;
    }

    private BaselineFlagship resolveBaselineFlagship(Long tenantId) {
        List<LlmServiceDO> services = serviceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getStatus, 1)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (services == null || services.isEmpty()) {
            return null;
        }
        List<Long> serviceIds = services.stream().map(LlmServiceDO::getServiceId).toList();
        Set<Long> chatOrResponsesIds = resolveTextGenerationCapableIds(serviceIds);
        if (chatOrResponsesIds.isEmpty()) {
            return null;
        }
        // 仅对支持对话的模型拉取定价、标签、画像覆写与价格分位，防止低价 Embedding/Rerank 偏移对话模型分档。
        List<Long> eligibleServiceIds = List.copyOf(chatOrResponsesIds);

        Map<Long, PricingSnapshot> basePrices = pricingResolver.resolveBaseBatch(tenantId, eligibleServiceIds);
        Map<Long, List<String>> tagsByService = metadataService.tagsByServiceIds(eligibleServiceIds);
        Map<Long, LlmServiceRouteProfileDO> profilesByService = new HashMap<>();
        List<LlmServiceRouteProfileDO> profileRows = routeProfileMapper.selectList(
                Wrappers.lambdaQuery(LlmServiceRouteProfileDO.class)
                        .eq(LlmServiceRouteProfileDO::getTenantId, tenantId)
                        .in(LlmServiceRouteProfileDO::getServiceId, eligibleServiceIds));
        if (profileRows != null) {
            for (LlmServiceRouteProfileDO row : profileRows) {
                profilesByService.put(row.getServiceId(), row);
            }
        }

        Map<Long, Double> pricePercentiles = computeBasePricePercentiles(eligibleServiceIds, basePrices);
        List<BaselineCandidate> autoPool = new ArrayList<>();
        List<BaselineCandidate> allPool = new ArrayList<>();

        for (LlmServiceDO service : services) {
            Long sid = service.getServiceId();
            if (!chatOrResponsesIds.contains(sid)) {
                continue;
            }
            PricingSnapshot price = basePrices.get(sid);
            if (!isEligibleBaseTokenPricing(price)) {
                continue;
            }
            LlmServiceRouteProfileDO override = profilesByService.get(sid);
            boolean participate = override == null || !Integer.valueOf(0).equals(override.getParticipateInAuto());
            List<String> tagList = tagsByService.getOrDefault(sid, List.of());
            RouteCandidateDescriptor desc = new RouteCandidateDescriptor(
                    sid, service.getName(), service.getProvider(), service.getModelName(),
                    service.getProviderSettings(), service.getContextWindow(), service.getMaxOutputTokens(),
                    service.getRateLimitRpm(), service.getRateLimitTpm(), Map.of(),
                    Set.copyOf(new LinkedHashSet<>(tagList)), participate,
                    override == null ? null : override.getCapabilityTier(),
                    override == null ? null : override.getGeneralScore(),
                    override == null ? null : override.getReasoningScore(),
                    override == null ? null : override.getCodingScore(),
                    override == null || override.getPriorityBoost() == null ? 0 : override.getPriorityBoost());
            ModelCapabilityProfile cap = profileResolver.resolve(desc, pricePercentiles.get(sid));
            BigDecimal blendedPrice = price.cacheMissInputPriceFen()
                    .add(price.outputPriceFen().multiply(BigDecimal.valueOf(2L)));
            BaselineCandidate candidate = new BaselineCandidate(service, price, cap, blendedPrice);
            allPool.add(candidate);
            if (participate) {
                autoPool.add(candidate);
            }
        }

        List<BaselineCandidate> targetPool = autoPool.isEmpty() ? allPool : autoPool;
        if (targetPool.isEmpty()) {
            return null;
        }
        targetPool.sort(Comparator.comparingInt((BaselineCandidate c) -> c.profile().capabilityTier()).reversed()
                .thenComparing(Comparator.comparingDouble((BaselineCandidate c) -> c.profile().generalScore()).reversed())
                .thenComparing(BaselineCandidate::blendedBasePrice, Comparator.reverseOrder())
                .thenComparingLong(c -> c.service().getServiceId()));
        BaselineCandidate top = targetPool.getFirst();
        return new BaselineFlagship(top.service(), top.basePricing());
    }

    private Set<Long> resolveTextGenerationCapableIds(List<Long> serviceIds) {
        List<LlmServiceCapabilityDO> caps = capabilityMapper.selectList(
                Wrappers.lambdaQuery(LlmServiceCapabilityDO.class)
                        .in(LlmServiceCapabilityDO::getServiceId, serviceIds));
        Map<Long, List<LlmServiceCapabilityDO>> byService = new HashMap<>();
        if (caps != null) {
            for (LlmServiceCapabilityDO cap : caps) {
                byService.computeIfAbsent(cap.getServiceId(), ignored -> new ArrayList<>()).add(cap);
            }
        }
        Set<Long> eligible = new LinkedHashSet<>();
        for (Long sid : serviceIds) {
            List<LlmServiceCapabilityDO> list = byService.get(sid);
            if (list == null || list.isEmpty()) {
                // 镜像历史兜底语义：无能力绑定行默认支持 CHAT_COMPLETIONS
                eligible.add(sid);
                continue;
            }
            for (LlmServiceCapabilityDO cap : list) {
                if (!Integer.valueOf(1).equals(cap.getEnabled())) {
                    continue;
                }
                if (ModelOperation.CHAT_COMPLETIONS.name().equals(cap.getOperation())
                        || ModelOperation.RESPONSES.name().equals(cap.getOperation())) {
                    eligible.add(sid);
                    break;
                }
            }
        }
        return eligible;
    }

    private Map<Long, LlmServiceDO> loadTenantServiceLookup(Long tenantId,
                                                            List<RoutingUsageAnalyticsPort.ModelRow> modelRows) {
        if (modelRows == null || modelRows.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = modelRows.stream()
                .map(RoutingUsageAnalyticsPort.ModelRow::serviceId)
                .filter(id -> id != null && id > 0L)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<LlmServiceDO> services = serviceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .in(LlmServiceDO::getServiceId, ids));
        Map<Long, LlmServiceDO> lookup = new HashMap<>(ids.size());
        if (services != null) {
            for (LlmServiceDO service : services) {
                lookup.put(service.getServiceId(), service);
            }
        }
        return lookup;
    }

    private boolean isEligibleBaseTokenPricing(PricingSnapshot price) {
        if (price == null || !price.priced() || price.billingMode() != BillingMode.TOKEN) {
            return false;
        }
        if (price.currency() != null && !CURRENCY_CNY.equalsIgnoreCase(price.currency())) {
            return false;
        }
        return price.cacheMissInputPriceFen() != null && price.outputPriceFen() != null;
    }

    private Map<Long, Double> computeBasePricePercentiles(List<Long> serviceIds,
                                                          Map<Long, PricingSnapshot> prices) {
        Map<Long, Double> values = new HashMap<>();
        List<Double> sorted = new ArrayList<>();
        for (Long sid : serviceIds) {
            PricingSnapshot price = prices.get(sid);
            if (!isEligibleBaseTokenPricing(price)) {
                continue;
            }
            double blended = price.cacheMissInputPriceFen()
                    .add(price.outputPriceFen().multiply(BigDecimal.valueOf(2L)))
                    .doubleValue();
            if (Double.isFinite(blended)) {
                values.put(sid, blended);
                sorted.add(blended);
            }
        }
        Map<Long, Double> ranks = new HashMap<>();
        if (sorted.size() <= 1) {
            return ranks;
        }
        sorted.sort(Double::compareTo);
        double min = sorted.getFirst();
        double max = sorted.getLast();
        if (Math.abs(max - min) < EPSILON) {
            return ranks;
        }
        values.forEach((sid, val) -> ranks.put(sid, Math.max(0.0D, Math.min(1.0D, (val - min) / (max - min)))));
        return ranks;
    }

    static BigDecimal computeCounterfactualCostFen(long inputTokens,
                                                   long cachedInputTokens,
                                                   long outputTokens,
                                                   PricingSnapshot basePricing) {
        long safeCached = Math.max(0L, Math.min(inputTokens, cachedInputTokens));
        long missTokens = Math.max(0L, inputTokens - safeCached);
        long safeOutput = Math.max(0L, outputTokens);
        BigDecimal missPrice = basePricing.cacheMissInputPriceFen();
        BigDecimal hitPrice = basePricing.cacheHitInputPriceFen() != null
                ? basePricing.cacheHitInputPriceFen() : missPrice;
        BigDecimal outPrice = basePricing.outputPriceFen();
        return BigDecimal.valueOf(missTokens).multiply(missPrice)
                .add(BigDecimal.valueOf(safeCached).multiply(hitPrice))
                .add(BigDecimal.valueOf(safeOutput).multiply(outPrice))
                .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
    }

    private static String ratioString(long numerator, long denominator) {
        if (denominator <= 0L || numerator <= 0L) {
            return "0";
        }
        return BigDecimal.valueOf(numerator)
                .divide(BigDecimal.valueOf(denominator), 6, RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString();
    }

    private static String formatFen(BigDecimal value) {
        BigDecimal safe = safeDecimal(value);
        if (safe.signum() == 0) {
            return "0";
        }
        return safe.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static BigDecimal safeDecimal(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private record BaselineCandidate(
            LlmServiceDO service,
            PricingSnapshot basePricing,
            ModelCapabilityProfile profile,
            BigDecimal blendedBasePrice) {
    }

    private record BaselineFlagship(LlmServiceDO service, PricingSnapshot basePricing) {
    }

    private record AuditBundle(LlmRouteAnalyticsRespDTO.AuditMetrics metrics) {
    }
}
