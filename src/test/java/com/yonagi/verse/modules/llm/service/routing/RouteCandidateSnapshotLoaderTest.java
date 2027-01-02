package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.domain.routing.CandidateRuntimeSnapshot;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.routing.ModelRuntimeMetricsTracker;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RouteCandidateSnapshotLoaderTest {

    private RouteCandidateCacheReader cacheReader;
    private LlmServiceMapper serviceMapper;
    private PricingResolver pricingResolver;
    private RateLimiter rateLimiter;
    private InvocationBudgetPort budgetPort;
    private CircuitBreaker circuitBreaker;
    private ModelRuntimeMetricsTracker metricsTracker;
    private RoutingMetricsRecorder metricsRecorder;
    private SimpleMeterRegistry meterRegistry;
    private RouteCandidateSnapshotLoader loader;

    @BeforeEach
    void setUp() {
        cacheReader = mock(RouteCandidateCacheReader.class);
        serviceMapper = mock(LlmServiceMapper.class);
        pricingResolver = mock(PricingResolver.class);
        rateLimiter = mock(RateLimiter.class);
        budgetPort = mock(InvocationBudgetPort.class);
        circuitBreaker = mock(CircuitBreaker.class);
        metricsTracker = new ModelRuntimeMetricsTracker(new LlmRoutingProperties(), null);
        metricsRecorder = new RoutingMetricsRecorder();
        meterRegistry = new SimpleMeterRegistry();
        metricsRecorder.setMeterRegistry(meterRegistry);
        loader = new RouteCandidateSnapshotLoader(
                cacheReader, serviceMapper, pricingResolver, rateLimiter,
                budgetPort, circuitBreaker, metricsTracker, metricsRecorder);
    }

    @Test
    void shadowReadOnlySkipsCallableRateAndBudgetIoWhileCustomPoolFiltersMembers() {
        TenantSnapshot tenant = tenant(10L, TenantPlanTier.STANDARD);
        LlmServiceDO m1 = service(101L, "m1", 20, 10_000);
        LlmServiceDO m2 = service(102L, "m2", 50, 20_000);
        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(m1, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT, true),
                entry(m2, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT, false)
        )));
        when(pricingResolver.resolveBatch(eq(10L), anyCollection(), any())).thenReturn(Map.of());

        // 1. shadowReadOnly=true 跳过 DB 可调用、限流水位与无锁预算查询
        RouteCandidateSnapshotLoader.PoolSnapshot shadowSnap =
                loader.loadPoolSnapshot(tenant, Set.of(102L), Instant.now(), true);
        assertEquals(1, shadowSnap.descriptors().size());
        assertEquals(102L, shadowSnap.descriptors().getFirst().serviceId());
        verify(serviceMapper, never()).selectCallableServiceIds(any());
        verify(rateLimiter, never()).peekModelUsage(anyList());
        verify(budgetPort, never()).findKnownUnavailableOrExhaustedModelIds(any(), anyCollection());

        // 2. 空自定义成员集合直接返回空快照，零额外 IO
        RouteCandidateSnapshotLoader.PoolSnapshot emptyCustom =
                loader.loadPoolSnapshot(tenant, Set.of(), Instant.now(), false);
        assertTrue(emptyCustom.isEmpty());
        verify(serviceMapper, never()).selectCallableServiceIds(any());
    }

    @Test
    void computesRateHeadroomRespectingPlanCapsAndDegradesSafelyOnRedisFailure() {
        TenantSnapshot standard = tenant(10L, TenantPlanTier.STANDARD);
        LlmServiceDO m1 = service(101L, "m1", 100, 10_000);
        LlmServiceDO m2 = service(102L, "m2", 100, 10_000);
        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(m1, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT, true),
                entry(m2, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT, true)
        )));
        when(serviceMapper.selectCallableServiceIds(10L)).thenReturn(List.of(101L, 102L));
        when(pricingResolver.resolveBatch(eq(10L), anyCollection(), any())).thenReturn(Map.of());
        when(budgetPort.findKnownUnavailableOrExhaustedModelIds(eq(10L), anyCollection())).thenReturn(Set.of(102L));
        when(rateLimiter.peekModelUsage(anyList())).thenReturn(Map.of(
                101L, new RateLimiter.ModelRateUsage(40L, 8_000L), // RPM=0.6, TPM=0.2 -> 取最小 0.2
                102L, new RateLimiter.ModelRateUsage(100L, 100L)   // RPM 饱和
        ));

        RouteCandidateSnapshotLoader.PoolSnapshot snap =
                loader.loadPoolSnapshot(standard, null, Instant.now(), false);
        CandidateRuntimeSnapshot rt1 = snap.runtimeByService().get(101L);
        CandidateRuntimeSnapshot rt2 = snap.runtimeByService().get(102L);
        assertFalse(rt1.modelRateSaturated());
        assertEquals(0.2D, rt1.rateHeadroomRatio(), 1.0E-6);
        assertFalse(rt1.budgetUnavailableOrExhausted());

        assertTrue(rt2.modelRateSaturated());
        assertEquals(0.0D, rt2.rateHeadroomRatio(), 1.0E-6);
        assertTrue(rt2.budgetUnavailableOrExhausted());

        // peekModelUsage Redis 故障时安全降级为余量 1.0 并记录 redis.degraded
        when(rateLimiter.peekModelUsage(anyList())).thenThrow(new RuntimeException("redis timeout"));
        RouteCandidateDescriptor desc = entry(m1, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT, true)
                .toDescriptor();
        CandidateRuntimeSnapshot singleNoBudget = loader.loadSingleRuntimeSnapshot(
                standard, desc, Instant.now(), false);
        assertEquals(1.0D, singleNoBudget.rateHeadroomRatio(), 1.0E-6);
        assertFalse(singleNoBudget.modelRateSaturated());
        assertFalse(singleNoBudget.budgetUnavailableOrExhausted());
        assertEquals(1.0D, meterRegistry.counter("verse.llm.routing.redis.degraded",
                "component", "rate_peek").count());
    }

    @Test
    void resolveRoutableTextSummaryFiltersProtocolEntitlementAndCallableIds() {
        TenantSnapshot standard = tenant(10L, TenantPlanTier.STANDARD);
        LlmServiceDO bedrockOptIn = service(201L, "bedrock", null, null);
        LlmServiceDO openaiOptOut = service(202L, "openai-custom", null, null);
        LlmServiceDO uncallable = service(203L, "offline", null, null);

        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(bedrockOptIn, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.BEDROCK_CONVERSE, true),
                entry(openaiOptOut, ModelOperation.RESPONSES, UpstreamProtocol.OPENAI_COMPAT, false),
                entry(uncallable, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT, true)
        )));
        when(serviceMapper.selectCallableServiceIds(10L)).thenReturn(List.of(201L, 202L));

        RouteCandidateSnapshotLoader.RoutableTextSummary summary =
                loader.resolveRoutableTextSummary(10L, standard.entitlement());
        assertEquals(Set.of(202L), summary.routableServiceIds());
        assertFalse(summary.defaultPoolHasRoutable(), "仅退出默认池的 202L 可路由，默认池不应标记可路由");

        // findCallableEntry 精确区分实时可调用、停用离线与不在池内
        assertTrue(loader.findCallableEntry(10L, 202L).isPresent());
        assertTrue(loader.findCallableEntry(10L, 203L).isEmpty());
        assertTrue(loader.findCallableEntry(10L, 999L).isEmpty());

        // loadSingleRuntimeSnapshot(includeSoftBudgetHint=true) 透传预算耗尽与 TPM 饱和
        LlmServiceDO tpmSvc = service(204L, "tpm-full", null, 500);
        when(pricingResolver.resolveBatch(eq(10L), anyCollection(), any())).thenReturn(Map.of());
        when(rateLimiter.peekModelUsage(anyList())).thenReturn(Map.of(204L, new RateLimiter.ModelRateUsage(1L, 500L)));
        when(budgetPort.findKnownUnavailableOrExhaustedModelIds(eq(10L), anyCollection())).thenReturn(Set.of(204L));
        CandidateRuntimeSnapshot withBudget = loader.loadSingleRuntimeSnapshot(
                standard, entry(tpmSvc, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT, true)
                        .toDescriptor(), Instant.now(), true);
        assertTrue(withBudget.modelRateSaturated());
        assertEquals(0.0D, withBudget.rateHeadroomRatio(), 1.0E-6);
        assertTrue(withBudget.budgetUnavailableOrExhausted());
    }

    private static TenantSnapshot tenant(Long id, TenantPlanTier tier) {
        return new TenantSnapshot(id, "t-" + id, "TEAM", tier, 1L, 1L, 1, 600, 100_000, 1, 1, 1);
    }

    private static LlmServiceDO service(Long id, String name, Integer rpm, Integer tpm) {
        LlmServiceDO svc = LlmServiceDO.builder()
                .serviceId(id).tenantId(10L).name(name).provider("openai").modelName("gpt-4o-mini")
                .status(1).contextWindow(128_000L).maxOutputTokens(8192L)
                .rateLimitRpm(rpm).rateLimitTpm(tpm).build();
        svc.setDelFlag(0);
        return svc;
    }

    private static RouteCandidateCacheReader.CachedCandidateEntry entry(
            LlmServiceDO svc, ModelOperation op, UpstreamProtocol protocol, boolean participate) {
        return new RouteCandidateCacheReader.CachedCandidateEntry(
                svc,
                List.of(new RouteCandidateCacheReader.OperationBinding(op.name(), protocol.name())),
                List.of(), participate, null, null, null, null, 0);
    }
}
