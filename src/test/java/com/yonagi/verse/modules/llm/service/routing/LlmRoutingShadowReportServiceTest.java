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
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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

        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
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
    void reportsShadowModeInactiveWhenDefaultGroupIsDisabled() {
        when(tenantAccess.requireMember(1L, 206L)).thenReturn(snapshot(206L, TenantPlanTier.STANDARD));
        when(smartModelRouter.resolvePolicy(206L)).thenReturn(new RoutePolicyConfig(
                1L, "auto", null, null,
                true, false, RouteStrategy.BALANCED, null, null,
                true, 1800, 3, UnpricedModelPolicy.MEDIAN_FALLBACK,
                true, 2L, true));
        when(statsStore.readWindow(206L, 7)).thenReturn(new ShadowWindowSnapshot(List.of(), false));

        LlmRouteShadowReportRespDTO resp = service.getShadowReport(1L, 206L, 7);

        assertTrue(resp.getEntitled());
        assertTrue(resp.getRoutingEnabled());
        assertFalse(resp.getShadowModeEnabled());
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

    @Test
    void topTransitionsTruncatesToTopTenSortedDeterministicallyAndAppendsOtherBucket() {
        when(tenantAccess.requireMember(1L, 205L)).thenReturn(snapshot(205L, TenantPlanTier.STANDARD));
        when(smartModelRouter.resolvePolicy(205L)).thenReturn(new RoutePolicyConfig(
                true, RouteStrategy.BALANCED, null, true, 1800, 3, UnpricedModelPolicy.MEDIAN_FALLBACK, true, 1L, true));

        // 构造 12 个常规分歧对（含同计数并列）+ 1 个 OTHER 溢出桶，验证仅保留 Top-10 常规对 + OTHER
        Map<String, PairBucket> pairs = new LinkedHashMap<>();
        for (int i = 1; i <= 12; i++) {
            long actualId = 100L + i;
            long shadowId = 200L + i;
            long count = (i == 5 || i == 6) ? 20L : (long) (30 - i);
            String key = actualId + ":" + shadowId;
            pairs.put(key, new PairBucket(key, false, count, count * 10_000L, count * 4_000L));
        }
        pairs.put("OTHER", new PairBucket("OTHER", true, 5L, 50_000L, 20_000L));

        LocalDate fixedDay = LocalDate.of(2026, 12, 31);
        DailyBucket bucket = new DailyBucket(
                fixedDay, 300L, 50L, 250L, 250L, 2_500_000L, 1_000_000L, 600L,
                Map.of("L2_MODERATE", 300L), pairs);
        when(statsStore.readWindow(205L, 1)).thenReturn(new ShadowWindowSnapshot(List.of(bucket), false));
        when(serviceMapper.selectList(any())).thenReturn(List.of());

        LlmRouteShadowReportRespDTO resp = service.getShadowReport(1L, 205L, 1);

        assertEquals(11, resp.getTopTransitions().size());
        // 常规项严格截断为 10 条，第 11 条为 OTHER 汇总
        assertFalse(resp.getTopTransitions().get(9).getOtherBucket());
        assertTrue(resp.getTopTransitions().get(10).getOtherBucket());
        assertEquals(5L, resp.getTopTransitions().get(10).getSampleCount());
        // 最高计数 29（101:201）排第一；并列 20（105:205 与 106:206）按 actualId 升序稳定排列
        assertEquals(101L, resp.getTopTransitions().getFirst().getActualServiceId());
        assertEquals(29L, resp.getTopTransitions().getFirst().getSampleCount());
        List<Long> topActualIds = resp.getTopTransitions().subList(0, 10).stream()
                .map(LlmRouteShadowReportRespDTO.TransitionItem::getActualServiceId)
                .toList();
        assertTrue(topActualIds.indexOf(105L) < topActualIds.indexOf(106L));
        assertFalse(topActualIds.contains(111L));
        assertFalse(topActualIds.contains(112L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shadowStoreSkipsNullActualServiceIdAndResetsViaPipeline() {
        org.springframework.data.redis.core.StringRedisTemplate redis =
                mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        LlmRoutingShadowStatsStore store = new LlmRoutingShadowStatsStore(redis);

        // actualServiceId 为空时绝不写 Redis，避免误计 samples/diverged
        store.recordSample(200L, null, null, 102L, "L1_SIMPLE", 3L, null, 0.2D);
        verify(redis, never()).execute(any(org.springframework.data.redis.core.script.RedisScript.class), anyList(), any(Object[].class));

        // reset 通过 executePipelined 逐键删除 38 个日桶，禁止使用多 Key delete(Collection)
        org.springframework.data.redis.core.RedisOperations<String, String> ops =
                mock(org.springframework.data.redis.core.RedisOperations.class);
        when(redis.executePipelined(any(org.springframework.data.redis.core.SessionCallback.class)))
                .thenAnswer(inv -> {
                    org.springframework.data.redis.core.SessionCallback<Object> cb = inv.getArgument(0);
                    cb.execute(ops);
                    return List.of();
                });

        store.reset(200L);
        verify(redis, times(1)).executePipelined(any(org.springframework.data.redis.core.SessionCallback.class));
        verify(redis, never()).delete(anyCollection());
        verify(ops, times(38)).delete(any(String.class));
    }

    private static TenantSnapshot snapshot(Long tenantId, TenantPlanTier tier) {
        return new TenantSnapshot(tenantId, "T", "TEAM", tier, 0L, 1L, 1, null, null, 1, 1, 1);
    }
}
