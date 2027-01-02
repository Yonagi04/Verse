package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfile;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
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
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricePeriodType;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import com.yonagi.verse.modules.usage.api.RoutingUsageAnalyticsPort;
import com.yonagi.verse.modules.usage.api.UsageGranularity;
import com.yonagi.verse.modules.usage.api.UsageReportingErrorCodeEnum;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageMapper;
import com.yonagi.verse.modules.usage.infra.projection.RoutingUsageProjection;
import com.yonagi.verse.modules.usage.service.RoutingUsageAnalyticsAdapter;
import com.yonagi.verse.modules.usage.service.UsageReportAccessPolicy;
import com.yonagi.verse.modules.usage.service.UsageReportFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmRoutingAnalyticsServiceTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private TenantAccessPort tenantAccess;
    private RoutingUsageAnalyticsPort usageAnalyticsPort;
    private LlmAuditLogMapper auditLogMapper;
    private LlmServiceMapper serviceMapper;
    private LlmServiceCapabilityMapper capabilityMapper;
    private LlmServiceRouteProfileMapper routeProfileMapper;
    private LlmMetadataService metadataService;
    private PricingResolver pricingResolver;
    private ModelCapabilityProfileResolver profileResolver;
    private LlmRoutePolicyMapper routePolicyMapper;
    private LlmRoutingAnalyticsService service;

    @BeforeEach
    void setUp() {
        tenantAccess = mock(TenantAccessPort.class);
        usageAnalyticsPort = mock(RoutingUsageAnalyticsPort.class);
        auditLogMapper = mock(LlmAuditLogMapper.class);
        serviceMapper = mock(LlmServiceMapper.class);
        capabilityMapper = mock(LlmServiceCapabilityMapper.class);
        routeProfileMapper = mock(LlmServiceRouteProfileMapper.class);
        metadataService = mock(LlmMetadataService.class);
        pricingResolver = mock(PricingResolver.class);
        profileResolver = mock(ModelCapabilityProfileResolver.class);
        routePolicyMapper = mock(LlmRoutePolicyMapper.class);
        RoutingModelEligibilityHelper eligibilityHelper =
                new RoutingModelEligibilityHelper(capabilityMapper, pricingResolver);
        service = new LlmRoutingAnalyticsService(
                tenantAccess, usageAnalyticsPort, auditLogMapper, serviceMapper,
                eligibilityHelper, routeProfileMapper, metadataService, pricingResolver,
                profileResolver, routePolicyMapper);
    }

    @Test
    void freeTenantReturnsUnentitledWithoutQueryingUsageOrAudit() {
        UserContext ctx = new UserContext().setUserId(10L).setCurrentTenantId(100L);
        when(tenantAccess.requireMember(10L, 100L)).thenReturn(snapshot(100L, TenantPlanTier.FREE, 0));

        LlmRouteAnalyticsRespDTO resp = service.getAnalytics(ctx, 100L, null, null, null, null, null);

        assertFalse(resp.getEntitled());
        assertNull(resp.getSummary());
        verify(usageAnalyticsPort, never()).summarize(any(), any(), any(), any(), any(), any(), any());
        verify(auditLogMapper, never()).selectRoutingAuditComplexityDistribution(any(), any(), any(), any(), any(), any());
    }

    @Test
    void standardTenantClipsAuditTo30DaysAndComputesBaseFlagshipSavingsWithCacheHit() {
        UserContext ctx = new UserContext().setUserId(11L).setCurrentTenantId(200L);
        when(tenantAccess.requireMember(11L, 200L)).thenReturn(snapshot(200L, TenantPlanTier.STANDARD, 1));

        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDateTime from = now.toLocalDate().minusDays(60).atStartOfDay();
        LocalDateTime to = now.toLocalDate().plusDays(1).atStartOfDay();

        // 2,000,000 输入 Token（含 1,000,000 缓存命中）+ 1,000,000 输出 Token
        // 旗舰 BASE 价：miss=1000 分/M, hit=500 分/M, out=3000 分/M -> 基准 = 1000 + 500 + 3000 = 4500 分
        // 实付 = 1200 分 -> 节省 = 3300 分（73.3333%）
        RoutingUsageAnalyticsPort.Overview overview = new RoutingUsageAnalyticsPort.Overview(
                200L, 150L, 145L, 5L,
                2_000_000L, 1_000_000L, 3_000_000L, new BigDecimal("1200"),
                150L, 0L,
                150L, 2_000_000L, 1_000_000L, 1_000_000L, new BigDecimal("1200"));
        RoutingUsageAnalyticsPort.RoutingUsageSummary summary = new RoutingUsageAnalyticsPort.RoutingUsageSummary(
                200L, false, 11L, null, null, from, to, 61, 90,
                overview,
                List.of(new RoutingUsageAnalyticsPort.StrategyRow("BALANCED", 150L, 3_000_000L, new BigDecimal("1200"))),
                List.of(new RoutingUsageAnalyticsPort.ModelRow(1001L, "deepseek-chat", 150L, 3_000_000L, new BigDecimal("1200"))),
                List.of());
        when(usageAnalyticsPort.summarize(ctx, 200L, from, to, null, null, null)).thenReturn(summary);

        LlmServiceDO mini = serviceEntity(1001L, "deepseek-chat", "deepseek");
        LlmServiceDO flagship = serviceEntity(1002L, "claude-sonnet", "anthropic");
        when(serviceMapper.selectList(any())).thenReturn(List.of(mini, flagship));
        when(capabilityMapper.selectList(any())).thenReturn(List.of(
                capEntity(1001L, ModelOperation.CHAT_COMPLETIONS.name()),
                capEntity(1002L, ModelOperation.CHAT_COMPLETIONS.name())));
        when(routeProfileMapper.selectList(any())).thenReturn(List.of());
        when(metadataService.tagsByServiceIds(any())).thenReturn(Map.of());

        PricingSnapshot miniBase = tokenPricing(1L, "100", "50", "200");
        PricingSnapshot flagshipBase = tokenPricing(2L, "1000", "500", "3000");
        when(pricingResolver.resolveBaseBatch(eq(200L), any())).thenReturn(Map.of(1001L, miniBase, 1002L, flagshipBase));
        when(profileResolver.resolve(any(), any())).thenAnswer(inv -> {
            var desc = inv.getArgument(0, com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor.class);
            return desc.serviceId().equals(1002L)
                    ? new ModelCapabilityProfile(3, 94, 91, 96, 78, 0, "CATALOG")
                    : new ModelCapabilityProfile(2, 85, 80, 86, 88, 0, "CATALOG");
        });

        LlmAuditLogMapper.RoutingComplexityRow compRow1 = new LlmAuditLogMapper.RoutingComplexityRow();
        compRow1.setComplexityTier("L1_SIMPLE");
        compRow1.setRequestCount(60L);
        compRow1.setLatencySumMs(120L);
        compRow1.setLatencySampleCount(60L);
        compRow1.setMaxLatencyMs(5);
        LlmAuditLogMapper.RoutingComplexityRow compRow2 = new LlmAuditLogMapper.RoutingComplexityRow();
        compRow2.setComplexityTier("L3_COMPLEX");
        compRow2.setRequestCount(20L);
        compRow2.setLatencySumMs(76L);
        compRow2.setLatencySampleCount(20L);
        compRow2.setMaxLatencyMs(7);
        when(auditLogMapper.selectRoutingAuditComplexityDistribution(eq(200L), eq(11L), eq(null), eq(null), any(), eq(to)))
                .thenReturn(List.of(compRow1, compRow2));

        LlmRouteAnalyticsRespDTO resp = service.getAnalytics(ctx, 200L, from, to, null, null, null);

        assertTrue(resp.getEntitled());
        assertFalse(resp.getCanReadAll());
        assertEquals("0.75", resp.getSummary().getAutoRatio());

        assertTrue(resp.getSavings().getAvailable());
        assertEquals(1002L, resp.getSavings().getBaselineServiceId());
        assertEquals("claude-sonnet", resp.getSavings().getBaselineModelAlias());
        assertEquals("4500", resp.getSavings().getBaselineEstimatedCostFen());
        assertEquals("1200", resp.getSavings().getActualPricedTokenCostFen());
        assertEquals("3300", resp.getSavings().getEstimatedSavingsFen());

        assertTrue(resp.getAuditMetrics().getAuditEnabled());
        assertTrue(resp.getAuditMetrics().getAuditWindowClipped());
        assertEquals(30, resp.getAuditMetrics().getAuditRetentionDays());
        assertEquals(80L, resp.getAuditMetrics().getAuditSampleCount());
        // (120 + 76) / 80 = 2.45；max(5, 7) = 7
        assertEquals(2.45D, resp.getAuditMetrics().getAvgRouteLatencyMs());
        assertEquals(7, resp.getAuditMetrics().getMaxRouteLatencyMs());

        // 验证审计仅单次查询，起点确实被裁剪到近 30 天内，且携带普通成员 effectiveUserId=11L
        ArgumentCaptor<LocalDateTime> auditFromCap = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(auditLogMapper, times(1))
                .selectRoutingAuditComplexityDistribution(eq(200L), eq(11L), eq(null), eq(null), auditFromCap.capture(), eq(to));
        LocalDateTime expectedFloor = now.toLocalDate().minusDays(30).atStartOfDay();
        assertFalse(auditFromCap.getValue().isBefore(expectedFloor));
    }

    @Test
    void savingsReportsUnavailableWhenNoPricedBaselineExists() {
        UserContext ctx = new UserContext().setUserId(12L).setCurrentTenantId(201L);
        when(tenantAccess.requireMember(12L, 201L)).thenReturn(snapshot(201L, TenantPlanTier.PREMIUM, 0));

        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDateTime from = now.toLocalDate().minusDays(7).atStartOfDay();
        LocalDateTime to = now.toLocalDate().plusDays(1).atStartOfDay();
        RoutingUsageAnalyticsPort.RoutingUsageSummary summary = new RoutingUsageAnalyticsPort.RoutingUsageSummary(
                201L, true, null, null, null, from, to, 8, 90,
                RoutingUsageAnalyticsPort.Overview.EMPTY, List.of(), List.of(), List.of());
        when(usageAnalyticsPort.summarize(ctx, 201L, from, to, null, null, null)).thenReturn(summary);
        when(serviceMapper.selectList(any())).thenReturn(List.of());
        when(auditLogMapper.selectRoutingAuditComplexityDistribution(any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        LlmRouteAnalyticsRespDTO resp = service.getAnalytics(ctx, 201L, from, to, null, null, null);

        assertFalse(resp.getSavings().getAvailable());
        assertEquals("NO_PRICED_BASELINE", resp.getSavings().getUnavailableReason());
        assertFalse(resp.getAuditMetrics().getAuditEnabled());
        assertNotNull(resp.getDailyTrend());
    }

    @Test
    void baselineFlagshipExcludesNonChatServicesFromPricePercentilesAndMetadataLookups() {
        UserContext ctx = new UserContext().setUserId(13L).setCurrentTenantId(202L);
        when(tenantAccess.requireMember(13L, 202L)).thenReturn(snapshot(202L, TenantPlanTier.STANDARD, 0));

        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDateTime from = now.toLocalDate().minusDays(3).atStartOfDay();
        LocalDateTime to = now.toLocalDate().plusDays(1).atStartOfDay();
        RoutingUsageAnalyticsPort.RoutingUsageSummary summary = new RoutingUsageAnalyticsPort.RoutingUsageSummary(
                202L, true, null, null, null, from, to, 4, 90,
                RoutingUsageAnalyticsPort.Overview.EMPTY, List.of(), List.of(), List.of());
        when(usageAnalyticsPort.summarize(ctx, 202L, from, to, null, null, null)).thenReturn(summary);

        // 2001 为极低价 Embedding（非对话），2002 / 2003 为对话模型
        LlmServiceDO embedding = serviceEntity(2001L, "text-embedding-3-small", "openai");
        LlmServiceDO chatLow = serviceEntity(2002L, "custom-chat-low", "openai");
        LlmServiceDO chatHigh = serviceEntity(2003L, "custom-chat-high", "openai");
        when(serviceMapper.selectList(any())).thenReturn(List.of(embedding, chatLow, chatHigh));
        when(capabilityMapper.selectList(any())).thenReturn(List.of(
                capEntity(2001L, ModelOperation.EMBEDDINGS.name()),
                capEntity(2002L, ModelOperation.CHAT_COMPLETIONS.name()),
                capEntity(2003L, ModelOperation.RESPONSES.name())));
        when(routeProfileMapper.selectList(any())).thenReturn(List.of());
        when(metadataService.tagsByServiceIds(any())).thenReturn(Map.of());
        when(pricingResolver.resolveBaseBatch(eq(202L), any())).thenReturn(Map.of(
                2001L, tokenPricing(1L, "1", "1", "1"),
                2002L, tokenPricing(2L, "100", "100", "200"),
                2003L, tokenPricing(3L, "300", "300", "600")));
        when(auditLogMapper.selectRoutingAuditComplexityDistribution(any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        Map<Long, Double> observedPercentiles = new HashMap<>();
        when(profileResolver.resolve(any(), any())).thenAnswer(inv -> {
            var desc = inv.getArgument(0, com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor.class);
            Double pct = inv.getArgument(1, Double.class);
            observedPercentiles.put(desc.serviceId(), pct);
            return new ModelCapabilityProfile(desc.serviceId().equals(2003L) ? 3 : 2, 85, 80, 85, 85, 0, "PRICE");
        });

        LlmRouteAnalyticsRespDTO resp = service.getAnalytics(ctx, 202L, from, to, null, null, null);

        assertEquals(2003L, resp.getSavings().getBaselineServiceId());
        // 价格分位仅在对话模型 [2002, 2003] 之间计算：2002 -> 0.0，2003 -> 1.0，未被低价 Embedding(2001) 拉偏
        assertEquals(0.0D, observedPercentiles.get(2002L));
        assertEquals(1.0D, observedPercentiles.get(2003L));
        assertFalse(observedPercentiles.containsKey(2001L));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Long>> priceIdsCap = ArgumentCaptor.forClass(Collection.class);
        verify(pricingResolver).resolveBaseBatch(eq(202L), priceIdsCap.capture());
        assertFalse(priceIdsCap.getValue().contains(2001L));
        assertTrue(priceIdsCap.getValue().containsAll(List.of(2002L, 2003L)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Long>> tagIdsCap = ArgumentCaptor.forClass(List.class);
        verify(metadataService).tagsByServiceIds(tagIdsCap.capture());
        assertFalse(tagIdsCap.getValue().contains(2001L));
    }

    @Test
    void adapterRejectsPremiumWindowExceeding90DaysHardCap() {
        UsageReportAccessPolicy accessPolicy = mock(UsageReportAccessPolicy.class);
        TokenUsageMapper tokenUsageMapper = mock(TokenUsageMapper.class);
        RoutingUsageAnalyticsAdapter adapter = new RoutingUsageAnalyticsAdapter(accessPolicy, tokenUsageMapper, tenantAccess);

        UserContext ctx = new UserContext().setUserId(20L).setCurrentTenantId(300L);
        LocalDateTime to = LocalDateTime.now(SHANGHAI).toLocalDate().plusDays(1).atStartOfDay();
        LocalDateTime from = to.minusDays(120);
        when(accessPolicy.resolveFilter(ctx, 300L, UsageGranularity.DAY, from, to, null, null, null))
                .thenReturn(new UsageReportFilter(300L, null, null, null, from, to, UsageGranularity.DAY, true));
        when(tenantAccess.requireActiveTenant(300L)).thenReturn(snapshot(300L, TenantPlanTier.PREMIUM, 1));

        ClientException ex = assertThrows(ClientException.class,
                () -> adapter.summarize(ctx, 300L, from, to, null, null, null));
        assertEquals(UsageReportingErrorCodeEnum.RANGE_INVALID.code(), ex.getErrorCode());
        verify(tokenUsageMapper, never()).selectRoutingAnalyticsDaily(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void adapterRollsUpOverviewFromDailyRowsAndShortCircuitsWhenNoRoutedTraffic() {
        UsageReportAccessPolicy accessPolicy = mock(UsageReportAccessPolicy.class);
        TokenUsageMapper tokenUsageMapper = mock(TokenUsageMapper.class);
        RoutingUsageAnalyticsAdapter adapter = new RoutingUsageAnalyticsAdapter(accessPolicy, tokenUsageMapper, tenantAccess);

        UserContext ctx = new UserContext().setUserId(21L).setCurrentTenantId(301L);
        LocalDateTime to = LocalDateTime.now(SHANGHAI).toLocalDate().plusDays(1).atStartOfDay();
        LocalDateTime from = to.minusDays(7);
        when(accessPolicy.resolveFilter(ctx, 301L, UsageGranularity.DAY, from, to, null, null, null))
                .thenReturn(new UsageReportFilter(301L, null, null, null, from, to, UsageGranularity.DAY, true));
        when(tenantAccess.requireActiveTenant(301L)).thenReturn(snapshot(301L, TenantPlanTier.STANDARD, 1));

        // 1. 仅有固定模型流量（routedRequests == 0）-> 短路跳过 strategies、models 与 aliases 重查询
        RoutingUsageProjection.DailyRow fixedOnly = new RoutingUsageProjection.DailyRow();
        fixedOnly.setDay("2026-12-30");
        fixedOnly.setTotalApiRequests(80L);
        fixedOnly.setRoutedRequests(0L);
        when(tokenUsageMapper.selectRoutingAnalyticsDaily(301L, null, null, null, null, from, to))
                .thenReturn(List.of(fixedOnly));

        RoutingUsageAnalyticsPort.RoutingUsageSummary zeroRouted =
                adapter.summarize(ctx, 301L, from, to, null, null, null);
        assertEquals(80L, zeroRouted.overview().totalApiRequests());
        assertEquals(0L, zeroRouted.overview().routedRequests());
        assertTrue(zeroRouted.strategies().isEmpty());
        assertTrue(zeroRouted.models().isEmpty());
        assertTrue(zeroRouted.routeAliases().isEmpty());
        verify(tokenUsageMapper, never()).selectRoutingAnalyticsStrategies(any(), any(), any(), any(), any(), any(), any());
        verify(tokenUsageMapper, never()).selectRoutingAnalyticsModels(any(), any(), any(), any(), any(), any(), any(), anyInt());
        verify(tokenUsageMapper, never()).selectRoutingAnalyticsAliases(any(), any(), any(), any(), any(), any(), anyInt());

        // 2. 存在多日路由流量 -> 精确上卷 Overview 并继续查询策略、模型与路由别名分布
        RoutingUsageProjection.DailyRow d1 = new RoutingUsageProjection.DailyRow();
        d1.setDay("2026-12-30");
        d1.setTotalApiRequests(50L);
        d1.setRoutedRequests(20L);
        d1.setRoutedSuccessRequests(18L);
        d1.setRoutedFailedRequests(2L);
        d1.setRoutedInputTokens(1000L);
        d1.setRoutedOutputTokens(500L);
        d1.setRoutedTotalTokens(1500L);
        d1.setRoutedActualCostFen(new BigDecimal("12.5"));
        d1.setPricedRoutedRequests(19L);
        d1.setUnpricedRoutedRequests(1L);
        d1.setPricedTokenRoutedRequests(19L);
        d1.setPricedTokenInputTokens(950L);
        d1.setPricedTokenCachedInputTokens(100L);
        d1.setPricedTokenOutputTokens(450L);
        d1.setPricedTokenActualCostFen(new BigDecimal("12.5"));

        RoutingUsageProjection.DailyRow d2 = new RoutingUsageProjection.DailyRow();
        d2.setDay("2026-12-31");
        d2.setTotalApiRequests(30L);
        d2.setRoutedRequests(10L);
        d2.setRoutedSuccessRequests(10L);
        d2.setRoutedFailedRequests(0L);
        d2.setRoutedInputTokens(600L);
        d2.setRoutedOutputTokens(400L);
        d2.setRoutedTotalTokens(1000L);
        d2.setRoutedActualCostFen(new BigDecimal("7.5"));
        d2.setPricedRoutedRequests(10L);
        d2.setUnpricedRoutedRequests(0L);
        d2.setPricedTokenRoutedRequests(10L);
        d2.setPricedTokenInputTokens(600L);
        d2.setPricedTokenCachedInputTokens(50L);
        d2.setPricedTokenOutputTokens(400L);
        d2.setPricedTokenActualCostFen(new BigDecimal("7.5"));

        RoutingUsageProjection.RouteAliasRow aliasRow = new RoutingUsageProjection.RouteAliasRow();
        aliasRow.setRouteAlias("auto:coding");
        aliasRow.setRequestCount(30L);
        aliasRow.setTotalTokens(2500L);
        aliasRow.setActualCostFen(new BigDecimal("20.0"));
        aliasRow.setPricedTokenRoutedRequests(29L);
        aliasRow.setPricedTokenInputTokens(1550L);
        aliasRow.setPricedTokenCachedInputTokens(150L);
        aliasRow.setPricedTokenOutputTokens(850L);
        aliasRow.setPricedTokenActualCostFen(new BigDecimal("20.0"));

        when(tokenUsageMapper.selectRoutingAnalyticsDaily(301L, null, null, null, null, from, to))
                .thenReturn(List.of(d1, d2));
        when(tokenUsageMapper.selectRoutingAnalyticsStrategies(301L, null, null, null, null, from, to))
                .thenReturn(List.of());
        when(tokenUsageMapper.selectRoutingAnalyticsModels(eq(301L), eq(null), eq(null), eq(null), eq(null), eq(from), eq(to), anyInt()))
                .thenReturn(List.of());
        when(tokenUsageMapper.selectRoutingAnalyticsAliases(eq(301L), eq(null), eq(null), eq(null), eq(from), eq(to), anyInt()))
                .thenReturn(List.of(aliasRow));

        RoutingUsageAnalyticsPort.RoutingUsageSummary rollup =
                adapter.summarize(ctx, 301L, from, to, null, null, null);
        assertEquals(80L, rollup.overview().totalApiRequests());
        assertEquals(30L, rollup.overview().routedRequests());
        assertEquals(28L, rollup.overview().routedSuccessRequests());
        assertEquals(2L, rollup.overview().routedFailedRequests());
        assertEquals(2500L, rollup.overview().routedTotalTokens());
        assertEquals(0, new BigDecimal("20.0").compareTo(rollup.overview().routedActualCostFen()));
        assertEquals(29L, rollup.overview().pricedTokenRoutedRequests());
        assertEquals(150L, rollup.overview().pricedTokenCachedInputTokens());
        assertEquals(1, rollup.routeAliases().size());
        assertEquals("auto:coding", rollup.routeAliases().getFirst().routeAlias());
        verify(tokenUsageMapper, times(1)).selectRoutingAnalyticsStrategies(301L, null, null, null, null, from, to);
        verify(tokenUsageMapper, times(1)).selectRoutingAnalyticsModels(eq(301L), eq(null), eq(null), eq(null), eq(null), eq(from), eq(to), anyInt());
        verify(tokenUsageMapper, times(1)).selectRoutingAnalyticsAliases(eq(301L), eq(null), eq(null), eq(null), eq(from), eq(to), anyInt());
    }

    @Test
    void routeAliasDrillDownEnrichesGroupStatusesAndComputesPerAliasSavings() {
        UserContext ctx = new UserContext().setUserId(11L).setCurrentTenantId(200L);
        when(tenantAccess.requireMember(11L, 200L)).thenReturn(snapshot(200L, TenantPlanTier.STANDARD, 1));

        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        LocalDateTime from = now.toLocalDate().minusDays(7).atStartOfDay();
        LocalDateTime to = now.toLocalDate().plusDays(1).atStartOfDay();

        RoutingUsageAnalyticsPort.Overview overview = new RoutingUsageAnalyticsPort.Overview(
                100L, 40L, 40L, 0L, 1_000_000L, 500_000L, 1_500_000L, new BigDecimal("500"),
                40L, 0L, 40L, 1_000_000L, 0L, 500_000L, new BigDecimal("500"));
        RoutingUsageAnalyticsPort.RouteAliasRow defaultRow = new RoutingUsageAnalyticsPort.RouteAliasRow(
                "auto", 60L, 1_000_000L, new BigDecimal("400"), 60L, 600_000L, 0L, 400_000L, new BigDecimal("400"));
        RoutingUsageAnalyticsPort.RouteAliasRow codingRow = new RoutingUsageAnalyticsPort.RouteAliasRow(
                "auto:coding", 40L, 1_500_000L, new BigDecimal("500"), 40L, 1_000_000L, 0L, 500_000L, new BigDecimal("500"));
        RoutingUsageAnalyticsPort.RouteAliasRow deletedRow = new RoutingUsageAnalyticsPort.RouteAliasRow(
                "auto:legacy", 10L, 100_000L, new BigDecimal("80"), 0L, 0L, 0L, 0L, BigDecimal.ZERO);

        RoutingUsageAnalyticsPort.RoutingUsageSummary summary = new RoutingUsageAnalyticsPort.RoutingUsageSummary(
                200L, true, null, null, null, from, to, 7, 30,
                overview, List.of(), List.of(), List.of(), List.of(defaultRow, codingRow, deletedRow));
        when(usageAnalyticsPort.summarize(ctx, 200L, from, to, null, null, null, "auto:coding")).thenReturn(summary);
        when(auditLogMapper.selectRoutingAuditComplexityDistributionByAlias(
                eq(200L), eq(null), eq(null), eq(null), eq("auto:coding"), any(), eq(to)))
                .thenReturn(List.of());

        LlmRoutePolicyDO codingPolicy = new LlmRoutePolicyDO();
        codingPolicy.setRouteAlias("auto:coding");
        codingPolicy.setDisplayName("研发代码旗舰池");
        codingPolicy.setEnabled(1);
        when(routePolicyMapper.selectList(any())).thenReturn(List.of(codingPolicy));

        LlmServiceDO flagship = serviceEntity(501L, "claude-opus", "anthropic");
        when(serviceMapper.selectList(any())).thenReturn(List.of(flagship));
        when(capabilityMapper.selectList(any())).thenReturn(List.of(capEntity(501L, "CHAT_COMPLETIONS")));
        when(pricingResolver.resolveBaseBatch(eq(200L), any())).thenReturn(Map.of(501L, tokenPricing(1L, "1000", "500", "2000")));
        when(metadataService.tagsByServiceIds(any())).thenReturn(Map.of());
        when(routeProfileMapper.selectList(any())).thenReturn(List.of());
        when(profileResolver.resolve(any(), any())).thenReturn(new ModelCapabilityProfile(3, 92, 92, 94, 80, 0, "CATALOG"));

        LlmRouteAnalyticsRespDTO resp = service.getAnalytics(ctx, 200L, from, to, null, null, null, " AUTO:CODING ");

        assertEquals("auto:coding", resp.getSelectedRouteAlias());
        assertEquals(3, resp.getRouteAliasDistribution().size());
        assertEquals("DEFAULT", resp.getRouteAliasDistribution().get(0).getGroupStatus());
        assertEquals("默认路由组", resp.getRouteAliasDistribution().get(0).getDisplayName());
        assertEquals("ACTIVE", resp.getRouteAliasDistribution().get(1).getGroupStatus());
        assertEquals("研发代码旗舰池", resp.getRouteAliasDistribution().get(1).getDisplayName());
        // baseline for coding = 1M*1000/1M + 0.5M*2000/1M = 2000; actual = 500 -> savings = 1500
        assertEquals("1500", resp.getRouteAliasDistribution().get(1).getEstimatedSavingsFen());
        assertEquals("DELETED", resp.getRouteAliasDistribution().get(2).getGroupStatus());
        assertEquals("auto:legacy", resp.getRouteAliasDistribution().get(2).getDisplayName());
        assertNull(resp.getRouteAliasDistribution().get(2).getEstimatedSavingsFen());
    }

    private static TenantSnapshot snapshot(Long tenantId, TenantPlanTier tier, int auditEnabled) {
        return new TenantSnapshot(tenantId, "T", "TEAM", tier, 0L, 1L, 1, null, null, 1, 1, auditEnabled);
    }

    private static LlmServiceDO serviceEntity(Long id, String name, String provider) {
        LlmServiceDO svc = new LlmServiceDO();
        svc.setServiceId(id);
        svc.setName(name);
        svc.setProvider(provider);
        svc.setModelName(name);
        svc.setStatus(1);
        svc.setDelFlag(0);
        return svc;
    }

    private static LlmServiceCapabilityDO capEntity(Long serviceId, String op) {
        LlmServiceCapabilityDO cap = new LlmServiceCapabilityDO();
        cap.setServiceId(serviceId);
        cap.setOperation(op);
        cap.setEnabled(1);
        cap.setUpstreamProtocol("OPENAI_COMPAT");
        return cap;
    }

    private static PricingSnapshot tokenPricing(Long id, String miss, String hit, String out) {
        return new PricingSnapshot(
                id, BillingMode.TOKEN, "CNY", PricePeriodType.BASE, null,
                new BigDecimal(miss), new BigDecimal(hit), new BigDecimal(out), null,
                Instant.now().minusSeconds(3600), null);
    }
}
