package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfile;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmAuditLogMapper;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
        service = new LlmRoutingAnalyticsService(
                tenantAccess, usageAnalyticsPort, auditLogMapper, serviceMapper,
                capabilityMapper, routeProfileMapper, metadataService, pricingResolver, profileResolver);
    }

    @Test
    void freeTenantReturnsUnentitledWithoutQueryingUsageOrAudit() {
        UserContext ctx = new UserContext().setUserId(10L).setCurrentTenantId(100L);
        when(tenantAccess.requireMember(10L, 100L)).thenReturn(snapshot(100L, TenantPlanTier.FREE, 0));

        LlmRouteAnalyticsRespDTO resp = service.getAnalytics(ctx, 100L, null, null, null, null, null);

        assertFalse(resp.getEntitled());
        assertNull(resp.getSummary());
        verify(usageAnalyticsPort, never()).summarize(any(), any(), any(), any(), any(), any(), any());
        verify(auditLogMapper, never()).selectRoutingAuditSummary(any(), any(), any(), any(), any(), any());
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

        LlmAuditLogMapper.RoutingAuditSummaryRow auditRow = new LlmAuditLogMapper.RoutingAuditSummaryRow();
        auditRow.setSampleCount(80L);
        auditRow.setAvgLatencyMs(2.45D);
        auditRow.setMaxLatencyMs(7);
        when(auditLogMapper.selectRoutingAuditSummary(eq(200L), eq(11L), eq(null), eq(null), any(), eq(to)))
                .thenReturn(auditRow);
        LlmAuditLogMapper.RoutingComplexityRow compRow = new LlmAuditLogMapper.RoutingComplexityRow();
        compRow.setComplexityTier("L1_SIMPLE");
        compRow.setRequestCount(60L);
        when(auditLogMapper.selectRoutingAuditComplexityDistribution(eq(200L), eq(11L), eq(null), eq(null), any(), eq(to)))
                .thenReturn(List.of(compRow));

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

        // 验证审计查询起点确实被裁剪到近 30 天内，且携带普通成员 effectiveUserId=11L
        ArgumentCaptor<LocalDateTime> auditFromCap = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(auditLogMapper).selectRoutingAuditSummary(eq(200L), eq(11L), eq(null), eq(null), auditFromCap.capture(), eq(to));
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
        when(auditLogMapper.selectRoutingAuditSummary(any(), any(), any(), any(), any(), any())).thenReturn(null);
        when(auditLogMapper.selectRoutingAuditComplexityDistribution(any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        LlmRouteAnalyticsRespDTO resp = service.getAnalytics(ctx, 201L, from, to, null, null, null);

        assertFalse(resp.getSavings().getAvailable());
        assertEquals("NO_PRICED_BASELINE", resp.getSavings().getUnavailableReason());
        assertFalse(resp.getAuditMetrics().getAuditEnabled());
        assertNotNull(resp.getDailyTrend());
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
        verify(tokenUsageMapper, never()).selectRoutingAnalyticsOverview(any(), any(), any(), any(), any(), any());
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
