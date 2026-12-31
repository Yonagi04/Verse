package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.routing.LlmRoutingShadowStatsStore;
import com.yonagi.verse.modules.llm.infra.routing.LlmRoutingShadowStatsStore.DailyBucket;
import com.yonagi.verse.modules.llm.infra.routing.LlmRoutingShadowStatsStore.PairBucket;
import com.yonagi.verse.modules.llm.infra.routing.LlmRoutingShadowStatsStore.ShadowWindowSnapshot;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteShadowReportRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmRoutingShadowReportServiceTest {

    private TenantAccessPort tenantAccess;
    private UserDirectoryPort userDirectory;
    private LlmRoutingProperties properties;
    private SmartModelRouter smartModelRouter;
    private LlmRoutingShadowStatsStore statsStore;
    private LlmServiceMapper serviceMapper;
    private LlmRoutingShadowReportService service;

    @BeforeEach
    void setUp() {
        tenantAccess = mock(TenantAccessPort.class);
        userDirectory = mock(UserDirectoryPort.class);
        properties = new LlmRoutingProperties();
        smartModelRouter = mock(SmartModelRouter.class);
        statsStore = mock(LlmRoutingShadowStatsStore.class);
        serviceMapper = mock(LlmServiceMapper.class);

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        TransactionTemplate txTemplate = new TransactionTemplate(txManager);

        service = new LlmRoutingShadowReportService(
                tenantAccess, userDirectory, properties, smartModelRouter,
                statsStore, serviceMapper, txTemplate);
    }

    @Test
    void rejectsOutOfRangeDays() {
        ClientException low = assertThrows(ClientException.class, () -> service.getShadowReport(1L, 100L, 0));
        ClientException high = assertThrows(ClientException.class, () -> service.getShadowReport(1L, 100L, 31));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID.code(), low.getErrorCode());
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID.code(), high.getErrorCode());
    }

    @Test
    void aggregatesBucketsAndTopDivergentTransitionsIncludingOtherBucket() {
        when(tenantAccess.requireMember(1L, 200L)).thenReturn(snapshot(200L, TenantPlanTier.STANDARD));
        when(smartModelRouter.resolvePolicy(200L)).thenReturn(new RoutePolicyConfig(
                true, RouteStrategy.BALANCED, null, true, 1800, 3, UnpricedModelPolicy.MEDIAN_FALLBACK, true, 1L, true));

        LocalDate today = LocalDate.now();
        DailyBucket day1 = new DailyBucket(
                today.minusDays(1), 10L, 3L, 7L, 8L,
                100_000L, 30_000L, 25L,
                Map.of("L1_SIMPLE", 6L, "L3_COMPLEX", 4L),
                Map.of(
                        "101:102", new PairBucket("101:102", false, 5L, 80_000L, 20_000L),
                        "OTHER", new PairBucket("OTHER", true, 2L, 20_000L, 10_000L)));
        DailyBucket day2 = new DailyBucket(
                today, 10L, 5L, 5L, 10L,
                100_000L, 70_000L, 15L,
                Map.of("L1_SIMPLE", 4L, "L2_MODERATE", 6L),
                Map.of("101:102", new PairBucket("101:102", false, 5L, 100_000L, 70_000L)));
        when(statsStore.readWindow(200L, 2)).thenReturn(new ShadowWindowSnapshot(List.of(day1, day2), false));

        LlmServiceDO svc101 = new LlmServiceDO();
        svc101.setServiceId(101L);
        svc101.setName("claude-sonnet");
        svc101.setProvider("anthropic");
        LlmServiceDO svc102 = new LlmServiceDO();
        svc102.setServiceId(102L);
        svc102.setName("deepseek-chat");
        svc102.setProvider("deepseek");
        when(serviceMapper.selectList(any())).thenReturn(List.of(svc101, svc102));

        LlmRouteShadowReportRespDTO resp = service.getShadowReport(1L, 200L, 2);

        assertTrue(resp.getEntitled());
        assertTrue(resp.getRoutingEnabled());
        assertTrue(resp.getShadowModeEnabled());
        assertFalse(resp.getDegraded());
        assertEquals(20L, resp.getTotalSamples());
        assertEquals(8L, resp.getMatchedSamples());
        assertEquals(12L, resp.getDivergedSamples());
        assertEquals("0.6", resp.getDivergenceRate());
        assertEquals(18L, resp.getPricedSamples());
        assertEquals("20", resp.getSampledActualCostFen());
        assertEquals("10", resp.getSampledShadowCostFen());
        assertEquals("10", resp.getSampledSavingsFen());
        assertEquals("0.5", resp.getEstimatedSavingsRate());
        assertEquals(2.0D, resp.getAvgRouteLatencyMs());

        assertEquals(2, resp.getTopTransitions().size());
        var first = resp.getTopTransitions().getFirst();
        assertFalse(first.getOtherBucket());
        assertEquals("claude-sonnet", first.getActualModelAlias());
        assertEquals("deepseek-chat", first.getShadowModelAlias());
        assertEquals(10L, first.getSampleCount());
        assertEquals("9", first.getSampledSavingsFen());
        assertTrue(resp.getTopTransitions().get(1).getOtherBucket());
    }

    @Test
    void resetRejectsFreeTenantWithoutTouchingRedis() {
        when(tenantAccess.lockActiveTenantForShare(300L)).thenReturn(snapshot(300L, TenantPlanTier.FREE));
        when(userDirectory.lockActiveUserForShare(9L))
                .thenReturn(Optional.of(new UserDirectoryPort.UserProfileView(9L, "u", "u", null, 1, 0, 1L)));

        ClientException ex = assertThrows(ClientException.class, () -> service.resetShadowReport(9L, 300L));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), ex.getErrorCode());
        verify(statsStore, never()).reset(any());
    }

    @Test
    void resetExecutesAfterShortAuthTransactionForPaidAdmin() {
        when(tenantAccess.lockActiveTenantForShare(400L)).thenReturn(snapshot(400L, TenantPlanTier.PREMIUM));
        when(userDirectory.lockActiveUserForShare(9L))
                .thenReturn(Optional.of(new UserDirectoryPort.UserProfileView(9L, "u", "u", null, 1, 0, 1L)));

        assertTrue(service.resetShadowReport(9L, 400L));
        verify(statsStore).reset(400L);
    }

    @Test
    void shadowStoreDegradesGracefullyWithoutRedis() {
        LlmRoutingShadowStatsStore noRedisStore = new LlmRoutingShadowStatsStore(null);
        noRedisStore.recordSample(1L, null, 10L, 20L, "L1_SIMPLE", 2L, 1.5D, 0.5D);
        ShadowWindowSnapshot snap = noRedisStore.readWindow(1L, 7);
        assertTrue(snap.degraded());
        assertEquals(7, snap.buckets().size());
    }

    private static TenantSnapshot snapshot(Long tenantId, TenantPlanTier tier) {
        return new TenantSnapshot(tenantId, "T", "TEAM", tier, 0L, 1L, 1, null, null, 1, 1, 1);
    }
}
