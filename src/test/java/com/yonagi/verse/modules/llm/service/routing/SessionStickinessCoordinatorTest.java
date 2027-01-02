package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.routing.CandidateRuntimeSnapshot;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.DynamicStickinessPolicy;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestFeatureExtractor;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.SessionIdentity;
import com.yonagi.verse.modules.llm.domain.routing.StickyAnchorState;
import com.yonagi.verse.modules.llm.domain.routing.StickyMigrationReason;
import com.yonagi.verse.modules.llm.domain.routing.TaskDomain;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.routing.ModelCatalogRegistry;
import com.yonagi.verse.modules.llm.infra.routing.SessionStickinessStore;
import com.yonagi.verse.modules.llm.service.UpstreamFailureException;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionStickinessCoordinatorTest {

    private LlmRoutingProperties properties;
    private SessionStickinessStore stickinessStore;
    private RoutingMetricsRecorder metricsRecorder;
    private SimpleMeterRegistry meterRegistry;
    private SessionStickinessCoordinator coordinator;

    @BeforeEach
    void setUp() {
        properties = new LlmRoutingProperties();
        stickinessStore = mock(SessionStickinessStore.class);
        metricsRecorder = new RoutingMetricsRecorder();
        meterRegistry = new SimpleMeterRegistry();
        metricsRecorder.setMeterRegistry(meterRegistry);
        coordinator = new SessionStickinessCoordinator(
                properties, new DynamicStickinessPolicy(), stickinessStore, metricsRecorder);
    }

    @Test
    void lookupPreservesGenerationOnTombstoneAndEscalationAndRecordsInvalidPromptCacheKey() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        RoutePolicyConfig policy = RoutePolicyConfig.defaultConfig(true);
        RouteAliasResolver.ResolvedRouteRequest resolved =
                RouteAliasResolver.resolve("auto:coding", RouteRequestOptions.of(null, "hdr-1"));

        // 1. 非法 prompt_cache_key 记录 invalid_skipped 并返回 NONE
        SessionIdentity invalidPck = new SessionIdentity(SessionIdentity.Source.PROMPT_CACHE_KEY, null, true);
        SessionStickinessCoordinator.StickyLookup invalidLookup = coordinator.lookup(
                ctx, 10L, resolved, invalidPck, ComplexityTier.L1_SIMPLE, policy, false);
        assertNull(invalidLookup.candidateStickyId());
        assertEquals(1.0D, meterRegistry.counter("verse.llm.routing.stickiness",
                "source", "prompt_cache_key", "result", "invalid_skipped").count());

        // 2. 墓碑态保留 generation=7
        SessionIdentity validPck = new SessionIdentity(SessionIdentity.Source.PROMPT_CACHE_KEY, "pck-1", false);
        when(stickinessStore.readDynamicAnchor(10L, 99L, "coding", validPck))
                .thenReturn(new StickyAnchorState(null, 0, 7L, 0, 1000L));
        SessionStickinessCoordinator.StickyLookup tombLookup = coordinator.lookup(
                ctx, 10L, resolved, validPck, ComplexityTier.L1_SIMPLE, policy, false);
        assertNull(tombLookup.candidateStickyId());
        assertFalse(tombLookup.brokenByEscalation());
        assertEquals(7L, tombLookup.anchor().generation());

        // 3. 复杂度跃升 >= 2 档打破粘性同时保留 generation=4
        when(stickinessStore.readDynamicAnchor(10L, 99L, "coding", validPck))
                .thenReturn(new StickyAnchorState(501L, 1, 4L, 0, 1000L));
        SessionStickinessCoordinator.StickyLookup escalated = coordinator.lookup(
                ctx, 10L, resolved, validPck, ComplexityTier.L3_COMPLEX, policy, false);
        assertNull(escalated.candidateStickyId());
        assertTrue(escalated.brokenByEscalation());
        assertEquals(4L, escalated.anchor().generation());
    }

    @Test
    void evaluateForScoringDistinguishesAnchorUnhealthyVsPerTurnIncompatibility() {
        RouteCandidateDescriptor candidate2 = descriptor(202L, "m2");
        RequestProfile profile = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        MultiObjectiveRouteScorer.QualityGateSelection gate = new MultiObjectiveRouteScorer().selectQualityGate(
                List.of(candidate2), Map.of(202L, healthyRuntime(202L)),
                new ModelCapabilityProfileResolver(new ModelCatalogRegistry()),
                profile, new ComplexityAssessment(ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.9D, false), null);
        SessionStickinessCoordinator.StickyLookup lookup = new SessionStickinessCoordinator.StickyLookup(
                201L, false, new StickyAnchorState(201L, 1, 3L, 0, 1000L));

        // 1. 单轮缺标签不兼容 -> stickyAnchorUnhealthy=false
        HardConstraintFilter.FilterOutcome missingTagOutcome = new HardConstraintFilter.FilterOutcome(
                List.of(candidate2), List.of(),
                List.of(new HardConstraintFilter.RejectedCandidate(201L, "m1", "MISSING_TAG:vision", false)));
        var incompatEval = coordinator.evaluateForScoring(
                lookup, missingTagOutcome, gate, Map.of(202L, healthyRuntime(202L)),
                profile, RouteStrategy.BALANCED, false);
        assertEquals(StickyMigrationReason.UNAVAILABLE, incompatEval.migrationReason());
        assertFalse(incompatEval.stickyAnchorUnhealthy());

        // 2. 运行态冷却 -> COOLDOWN 且 stickyAnchorUnhealthy=true
        HardConstraintFilter.FilterOutcome cooldownOutcome = new HardConstraintFilter.FilterOutcome(
                List.of(candidate2), List.of(),
                List.of(new HardConstraintFilter.RejectedCandidate(201L, "m1", "IN_COOLDOWN", true)));
        var cooldownEval = coordinator.evaluateForScoring(
                lookup, cooldownOutcome, gate, Map.of(202L, healthyRuntime(202L)),
                profile, RouteStrategy.BALANCED, false);
        assertEquals(StickyMigrationReason.COOLDOWN, cooldownEval.migrationReason());
        assertTrue(cooldownEval.stickyAnchorUnhealthy());

        // 3. 主动退出默认 auto 池 -> UNAVAILABLE 且 stickyAnchorUnhealthy=true
        HardConstraintFilter.FilterOutcome optOutOutcome = new HardConstraintFilter.FilterOutcome(
                List.of(candidate2), List.of(),
                List.of(new HardConstraintFilter.RejectedCandidate(201L, "m1", "OPTED_OUT_OF_AUTO", false)));
        var optOutEval = coordinator.evaluateForScoring(
                lookup, optOutOutcome, gate, Map.of(202L, healthyRuntime(202L)),
                profile, RouteStrategy.BALANCED, false);
        assertEquals(StickyMigrationReason.UNAVAILABLE, optOutEval.migrationReason());
        assertTrue(optOutEval.stickyAnchorUnhealthy());
    }

    @Test
    void terminalCallbacksHandleMigrationSuccessFallbackAndFailureTombstoneSafely() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = new TenantSnapshot(10L, "t", "TEAM", TenantPlanTier.STANDARD,
                1L, 1L, 1, 600, 100_000, 1, 1, 1);
        LlmServiceDO anchorSvc = LlmServiceDO.builder().serviceId(301L).tenantId(10L).name("a").build();
        LlmServiceDO targetSvc = LlmServiceDO.builder().serviceId(302L).tenantId(10L).name("b").build();
        RequestProfile profile = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        SessionIdentity identity = new SessionIdentity(SessionIdentity.Source.PROMPT_CACHE_KEY, "pck-x", false);
        RoutingPlan migratedPlan = new RoutingPlan(
                "auto", RouteStrategy.BALANCED, RouteStrategy.BALANCED.defaultWeights(),
                new ComplexityAssessment(ComplexityTier.L2_MODERATE, TaskDomain.GENERAL, 40, 0.9D, false),
                profile, RoutePolicyConfig.defaultConfig(true),
                List.of(new RoutingPlan.PlannedCandidate(targetSvc, UpstreamProtocol.OPENAI_COMPAT, null)),
                List.of(), 5L, null, false, false, identity,
                new StickyAnchorState(301L, 2, 5L, 0, 1000L),
                StickyMigrationReason.LATENCY_GLOBAL, 800.0D, 0L, false);

        // 1. 回落原锚点 301L 成功：提交 CAS 但不记 migration success
        when(stickinessStore.commitDynamicAnchor(anyLong(), anyLong(), anyString(), any(),
                anyLong(), anyLong(), eq(301L), anyInt(), anyBoolean(), anyInt()))
                .thenReturn(SessionStickinessStore.AnchorWriteOutcome.REFRESHED);
        UsageBreakdown usage = new UsageBreakdown(1000L, 400L, 0L, 100L, 1100L, "EXACT", "openai", null, true);
        coordinator.onExecutionSuccess(ctx, tenant, migratedPlan, anchorSvc, 0L, 400L, usage);
        assertEquals(0.0D, meterRegistry.counter("verse.llm.routing.stickiness.migration",
                "source", "prompt_cache_key", "reason", "latency_global", "outcome", "success").count());
        assertEquals(1000.0D, meterRegistry.counter("verse.llm.routing.cache.input.tokens",
                "sticky_hit", "false").count());

        // 2. 终态失败：stickyAnchorUnhealthy=false 时仅记迁移失败，严禁墓碑失效健康锚点
        coordinator.onExecutionFailure(ctx, tenant, migratedPlan, false);
        verify(stickinessStore, never()).invalidateDynamicAnchor(
                anyLong(), anyLong(), anyString(), any(), anyLong(), anyLong(), anyInt());
        assertEquals(1.0D, meterRegistry.counter("verse.llm.routing.stickiness.migration",
                "source", "prompt_cache_key", "reason", "latency_global", "outcome", "failed").count());

        // 3. 终态失败：stickyAnchorUnhealthy=true 时执行 CAS 墓碑失效
        when(stickinessStore.invalidateDynamicAnchor(10L, 99L, "default", identity, 5L, 301L, 1800))
                .thenReturn(SessionStickinessStore.AnchorWriteOutcome.INVALIDATED);
        coordinator.onExecutionFailure(ctx, tenant, migratedPlan, true);
        verify(stickinessStore).invalidateDynamicAnchor(10L, 99L, "default", identity, 5L, 301L, 1800);
        assertEquals(1.0D, meterRegistry.counter("verse.llm.routing.stickiness.anchor.writes",
                "source", "prompt_cache_key", "outcome", "invalidated").count());

        // 4. STATIC 模式终态成功走 v1 写粘性，且支持自定义路由组段隔离
        properties.getStickiness().setMode(LlmRoutingProperties.StickinessMode.STATIC);
        RoutePolicyConfig codingPolicy = new RoutePolicyConfig(
                2L, "auto:coding", "代码池", null, true, true, RouteStrategy.QUALITY_FIRST, null, null,
                true, 1200, 3, com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy.MEDIAN_FALLBACK,
                false, 1L, true);
        RoutingPlan staticPlan = new RoutingPlan(
                "auto:coding", RouteStrategy.QUALITY_FIRST, RouteStrategy.QUALITY_FIRST.defaultWeights(),
                new ComplexityAssessment(ComplexityTier.L2_MODERATE, TaskDomain.CODING, 60, 0.9D, false),
                profile, codingPolicy,
                List.of(new RoutingPlan.PlannedCandidate(targetSvc, UpstreamProtocol.OPENAI_COMPAT, null)),
                List.of(), 3L, "hdr-static-1", true);
        coordinator.onExecutionSuccess(ctx, tenant, staticPlan, targetSvc, 0L, 300L, null);
        verify(stickinessStore).writeStaticAnchor(10L, 99L, "coding", "hdr-static-1", 302L, 2, 1200);

        // STATIC 模式下复杂度跃升 >= 2 档打破粘性
        when(stickinessStore.readStaticAnchor(10L, 99L, "coding", "hdr-static-1"))
                .thenReturn(java.util.Optional.of(new SessionStickinessStore.StaticAnchor(302L, 1)));
        SessionStickinessCoordinator.StickyLookup staticBroken = coordinator.lookup(
                ctx, 10L, RouteAliasResolver.resolve("auto:coding", RouteRequestOptions.of(null, "hdr-static-1")),
                SessionIdentity.NONE, ComplexityTier.L3_COMPLEX, codingPolicy, false);
        assertNull(staticBroken.candidateStickyId());
        assertTrue(staticBroken.brokenByEscalation());
    }

    @Test
    void classifiesAnchorInvalidatingFailuresAccurately() {
        assertFalse(SessionStickinessCoordinator.isAnchorInvalidatingFailure(null));
        assertTrue(SessionStickinessCoordinator.isAnchorInvalidatingFailure(new TimeoutException("timeout")));
        assertTrue(SessionStickinessCoordinator.isAnchorInvalidatingFailure(upstreamErr(401, false)));
        assertTrue(SessionStickinessCoordinator.isAnchorInvalidatingFailure(upstreamErr(403, false)));
        assertTrue(SessionStickinessCoordinator.isAnchorInvalidatingFailure(upstreamErr(408, false)));
        assertTrue(SessionStickinessCoordinator.isAnchorInvalidatingFailure(upstreamErr(429, true)));
        assertTrue(SessionStickinessCoordinator.isAnchorInvalidatingFailure(upstreamErr(500, true)));
        assertFalse(SessionStickinessCoordinator.isAnchorInvalidatingFailure(upstreamErr(400, false)));
        assertFalse(SessionStickinessCoordinator.isAnchorInvalidatingFailure(upstreamErr(404, false)));
        assertFalse(SessionStickinessCoordinator.isAnchorInvalidatingFailure(upstreamErr(422, false)));
        assertTrue(SessionStickinessCoordinator.isAnchorInvalidatingFailure(upstreamErr(null, true)));
        assertFalse(SessionStickinessCoordinator.isAnchorInvalidatingFailure(upstreamErr(null, false)));
    }

    private static UpstreamFailureException upstreamErr(Integer status, boolean healthFailure) {
        return new UpstreamFailureException("err", LlmForwardErrorCodeEnum.UPSTREAM_ERROR,
                false, UpstreamExecutionOutcome.REJECTED, healthFailure, status, null);
    }

    private static RouteCandidateDescriptor descriptor(Long id, String name) {
        return new RouteCandidateDescriptor(id, name, "openai", "gpt-4o", null, 128_000L, 8192L,
                null, null, Map.of(ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT),
                Set.of(), true, null, null, null, null, 0);
    }

    private static CandidateRuntimeSnapshot healthyRuntime(Long id) {
        return new CandidateRuntimeSnapshot(id, false, 0L, 500.0D, 1_000.0D, 5, 1.0D,
                1.0D, 1.0D, false, false, PricingSnapshot.unpriced(), 5, null);
    }
}
