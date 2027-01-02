package com.yonagi.verse.modules.llm.service.routing;

import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.RouteRateLimitException;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.routing.CandidateRuntimeSnapshot;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.CooldownReason;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestFeatureExtractor;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.SessionIdentity;
import com.yonagi.verse.modules.llm.domain.routing.TaskDomain;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.routing.ModelCatalogRegistry;
import com.yonagi.verse.modules.llm.infra.routing.SessionStickinessStore;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResponsesBindingRouterTest {

    private LlmRoutingProperties properties;
    private SessionStickinessStore stickinessStore;
    private RouteCandidateSnapshotLoader snapshotLoader;
    private RoutingMetricsRecorder metricsRecorder;
    private SimpleMeterRegistry meterRegistry;
    private ResponsesBindingRouter bindingRouter;

    @BeforeEach
    void setUp() {
        properties = new LlmRoutingProperties();
        stickinessStore = mock(SessionStickinessStore.class);
        snapshotLoader = mock(RouteCandidateSnapshotLoader.class);
        metricsRecorder = new RoutingMetricsRecorder();
        meterRegistry = new SimpleMeterRegistry();
        metricsRecorder.setMeterRegistry(meterRegistry);
        bindingRouter = new ResponsesBindingRouter(
                properties, stickinessStore, snapshotLoader,
                new HardConstraintFilter(),
                new ModelCapabilityProfileResolver(new ModelCatalogRegistry()),
                new MultiObjectiveRouteScorer(),
                metricsRecorder);
    }

    @Test
    void failClosedAndMissDoNotInvokeLazyClassifierOrSnapshotLoader() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = tenant(10L);
        RouteAliasResolver.ResolvedRouteRequest resolved =
                RouteAliasResolver.resolve("auto", RouteRequestOptions.EMPTY);
        RoutePolicyResolver.TargetGroupResolution target =
                new RoutePolicyResolver.TargetGroupResolution(RoutePolicyConfig.defaultConfig(true), null);
        RequestProfile profile = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto\",\"previous_response_id\":\"resp_1\",\"input\":\"hi\"}",
                ModelOperation.RESPONSES);
        SessionIdentity identity = new SessionIdentity(SessionIdentity.Source.PREVIOUS_RESPONSE_ID, "resp_1", false);
        AtomicInteger classifyCalls = new AtomicInteger();

        // 1. Redis 异常严格 Fail-Closed 503，不触发分类与候选加载
        when(stickinessStore.lookupResponsesBinding(10L, 99L, "resp_1"))
                .thenThrow(new SessionStickinessStore.ResponsesBindingStoreException("redis down"));
        ClientException redisEx = assertThrows(ClientException.class, () -> bindingRouter.planPinned(
                ctx, tenant, resolved, target, profile, identity,
                () -> {
                    classifyCalls.incrementAndGet();
                    return l1Assessment();
                }, Instant.now(), System.nanoTime()));
        assertEquals(LlmForwardErrorCodeEnum.ROUTER_FAILED.code(), redisEx.getErrorCode());
        assertEquals(0, classifyCalls.get());
        verify(snapshotLoader, never()).findCallableEntry(anyLong(), anyLong());

        // 2. 映射缺失 400 A000815，同样零分类
        doReturn(Optional.empty()).when(stickinessStore).lookupResponsesBinding(10L, 99L, "resp_1");
        ClientException missEx = assertThrows(ClientException.class, () -> bindingRouter.planPinned(
                ctx, tenant, resolved, target, profile, identity,
                () -> {
                    classifyCalls.incrementAndGet();
                    return l1Assessment();
                }, Instant.now(), System.nanoTime()));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_NOT_FOUND.code(), missEx.getErrorCode());
        assertEquals(0, classifyCalls.get());
    }

    @Test
    void enforcesDriftSmoothDrainAndExactRateLimitRetryAfter() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = tenant(10L);
        Instant now = Instant.parse("2026-12-31T10:00:40Z"); // 本分钟剩余 20s
        RouteAliasResolver.ResolvedRouteRequest resolved =
                RouteAliasResolver.resolve("auto", RouteRequestOptions.EMPTY);
        RoutePolicyResolver.TargetGroupResolution defaultTarget =
                new RoutePolicyResolver.TargetGroupResolution(RoutePolicyConfig.defaultConfig(true), null);
        RequestProfile profile = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto\",\"previous_response_id\":\"resp_1\",\"input\":\"hi\"}",
                ModelOperation.RESPONSES);
        SessionIdentity identity = new SessionIdentity(SessionIdentity.Source.PREVIOUS_RESPONSE_ID, "resp_1", false);

        LlmServiceDO svc = LlmServiceDO.builder()
                .serviceId(501L).tenantId(10L).name("gpt-4o").provider("openai").modelName("gpt-4o")
                .status(1).contextWindow(128_000L).maxOutputTokens(8192L).build();
        RouteCandidateCacheReader.CachedCandidateEntry drainingEntry =
                new RouteCandidateCacheReader.CachedCandidateEntry(
                        svc,
                        List.of(new RouteCandidateCacheReader.OperationBinding(
                                ModelOperation.RESPONSES.name(), UpstreamProtocol.OPENAI_COMPAT.name())),
                        List.of(), false, null, null, null, null, 0);

        when(stickinessStore.lookupResponsesBinding(10L, 99L, "resp_1"))
                .thenReturn(Optional.of(new SessionStickinessStore.ResponsesBinding(501L, "openai", "gpt-4o")));
        when(snapshotLoader.findCallableEntry(10L, 501L)).thenReturn(Optional.of(drainingEntry));

        // 1. 默认组 participateInAuto=false -> Smooth Drain 放行并跳过无锁软预算提示
        when(snapshotLoader.loadSingleRuntimeSnapshot(eq(tenant), any(), eq(now), eq(false)))
                .thenReturn(runtime(501L, false, 0L, null, false));
        RoutingPlan drainingPlan = bindingRouter.planPinned(
                ctx, tenant, resolved, defaultTarget, profile, identity, this::l1Assessment, now, System.nanoTime());
        assertTrue(drainingPlan.pinned());
        assertEquals(1, drainingPlan.candidates().size());
        assertEquals(1.0D, meterRegistry.counter("verse.llm.routing.responses.binding",
                "action", "lookup", "outcome", "hit_draining").count());

        // 2. 429 冷却 -> 抛 RouteRateLimitException 且 Retry-After 向上取整秒
        when(snapshotLoader.loadSingleRuntimeSnapshot(eq(tenant), any(), eq(now), eq(false)))
                .thenReturn(runtime(501L, false, 2_100L, CooldownReason.RATE_LIMIT, false));
        RouteRateLimitException cooldownEx = assertThrows(RouteRateLimitException.class,
                () -> bindingRouter.planPinned(ctx, tenant, resolved, defaultTarget, profile, identity,
                        this::l1Assessment, now, System.nanoTime()));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_RATE_LIMITED.code(), cooldownEx.getErrorCode());
        assertEquals(3L, cooldownEx.getRetryAfterSeconds());

        // 3. 模型级本分钟限流饱和 -> 抛 RouteRateLimitException 且 Retry-After 为当前分钟剩余秒数 20s
        when(snapshotLoader.loadSingleRuntimeSnapshot(eq(tenant), any(), eq(now), eq(false)))
                .thenReturn(runtime(501L, false, 0L, null, true));
        RouteRateLimitException satEx = assertThrows(RouteRateLimitException.class,
                () -> bindingRouter.planPinned(ctx, tenant, resolved, defaultTarget, profile, identity,
                        this::l1Assessment, now, System.nanoTime()));
        assertEquals(20L, satEx.getRetryAfterSeconds());

        // 4. 原模型熔断 -> 400 A000816
        when(snapshotLoader.loadSingleRuntimeSnapshot(eq(tenant), any(), eq(now), eq(false)))
                .thenReturn(runtime(501L, true, 0L, null, false));
        ClientException cbEx = assertThrows(ClientException.class,
                () -> bindingRouter.planPinned(ctx, tenant, resolved, defaultTarget, profile, identity,
                        this::l1Assessment, now, System.nanoTime()));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE.code(), cbEx.getErrorCode());

        // 5. 配置漂移（模型名变更或供应商变更）-> 400 A000816
        when(stickinessStore.lookupResponsesBinding(10L, 99L, "resp_1"))
                .thenReturn(Optional.of(new SessionStickinessStore.ResponsesBinding(501L, "openai", "gpt-3.5")));
        ClientException driftEx = assertThrows(ClientException.class,
                () -> bindingRouter.planPinned(ctx, tenant, resolved, defaultTarget, profile, identity,
                        this::l1Assessment, now, System.nanoTime()));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE.code(), driftEx.getErrorCode());

        when(stickinessStore.lookupResponsesBinding(10L, 99L, "resp_1"))
                .thenReturn(Optional.of(new SessionStickinessStore.ResponsesBinding(501L, "azure", "gpt-4o")));
        ClientException providerDriftEx = assertThrows(ClientException.class,
                () -> bindingRouter.planPinned(ctx, tenant, resolved, defaultTarget, profile, identity,
                        this::l1Assessment, now, System.nanoTime()));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE.code(), providerDriftEx.getErrorCode());

        // 6. 自定义组不含 501L -> 400 A000816
        when(stickinessStore.lookupResponsesBinding(10L, 99L, "resp_1"))
                .thenReturn(Optional.of(new SessionStickinessStore.ResponsesBinding(501L, "openai", "gpt-4o")));
        RoutePolicyResolver.TargetGroupResolution customTarget =
                new RoutePolicyResolver.TargetGroupResolution(RoutePolicyConfig.defaultConfig(true), Set.of(502L));
        ClientException outOfGroup = assertThrows(ClientException.class,
                () -> bindingRouter.planPinned(ctx, tenant, resolved, customTarget, profile, identity,
                        this::l1Assessment, now, System.nanoTime()));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE.code(), outOfGroup.getErrorCode());

        // 7. 原模型静态上下文不足 -> 400 A000816
        RequestProfile largeProfile = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto\",\"previous_response_id\":\"resp_1\",\"input\":\"" + "x".repeat(120) + "\"}",
                ModelOperation.RESPONSES);
        LlmServiceDO tinyCtxSvc = LlmServiceDO.builder()
                .serviceId(501L).tenantId(10L).name("gpt-4o").provider("openai").modelName("gpt-4o")
                .status(1).contextWindow(10L).maxOutputTokens(8192L).build();
        RouteCandidateCacheReader.CachedCandidateEntry tinyEntry =
                new RouteCandidateCacheReader.CachedCandidateEntry(
                        tinyCtxSvc,
                        List.of(new RouteCandidateCacheReader.OperationBinding(
                                ModelOperation.RESPONSES.name(), UpstreamProtocol.OPENAI_COMPAT.name())),
                        List.of(), true, null, null, null, null, 0);
        when(snapshotLoader.findCallableEntry(10L, 501L)).thenReturn(Optional.of(tinyEntry));
        when(snapshotLoader.loadSingleRuntimeSnapshot(eq(tenant), any(), eq(now), eq(false)))
                .thenReturn(runtime(501L, false, 0L, null, false));
        ClientException staticFail = assertThrows(ClientException.class,
                () -> bindingRouter.planPinned(ctx, tenant, resolved, defaultTarget, largeProfile, identity,
                        this::l1Assessment, now, System.nanoTime()));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE.code(), staticFail.getErrorCode());
    }

    @Test
    void recordsTerminalValidBindingDeletesOnUpstream404AndCalculatesMinuteRemaining() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = tenant(10L);
        LlmServiceDO svc = LlmServiceDO.builder()
                .serviceId(501L).tenantId(10L).provider("openai").modelName("gpt-4o").build();
        when(stickinessStore.isAvailable()).thenReturn(true);
        when(stickinessStore.saveResponsesBinding(10L, 99L, "resp_ok", 501L, "openai", "gpt-4o", 43_200L))
                .thenReturn(true);
        when(stickinessStore.saveResponsesBinding(10L, 99L, "resp_fail", 501L, "openai", "gpt-4o", 43_200L))
                .thenReturn(false);

        // 含 error、status!=completed、非字符串 id、非法空白 id 均跳过写绑
        bindingRouter.recordBindingIfTerminalValid(10L, 99L, svc,
                JSONObject.of("id", "resp_err", "error", "boom", "status", "completed"));
        bindingRouter.recordBindingIfTerminalValid(10L, 99L, svc,
                JSONObject.of("id", "resp_inc", "status", "incomplete"));
        bindingRouter.recordBindingIfTerminalValid(10L, 99L, svc,
                JSONObject.of("id", 12345, "status", "completed"));
        bindingRouter.recordBindingIfTerminalValid(10L, 99L, svc,
                JSONObject.of("id", "   ", "status", "completed"));
        verify(stickinessStore, never()).saveResponsesBinding(
                anyLong(), anyLong(), any(), anyLong(), any(), any(), anyLong());

        // 合法 completed 写入并记录 saved；Redis 写入失败记录 redis_error
        bindingRouter.recordBindingIfTerminalValid(10L, 99L, svc,
                JSONObject.of("id", "resp_ok", "status", "completed"));
        bindingRouter.recordBindingIfTerminalValid(10L, 99L, svc,
                JSONObject.of("id", "resp_fail"));
        verify(stickinessStore).saveResponsesBinding(10L, 99L, "resp_ok", 501L, "openai", "gpt-4o", 43_200L);
        assertEquals(1.0D, meterRegistry.counter("verse.llm.routing.responses.binding",
                "action", "record", "outcome", "saved").count());
        assertEquals(1.0D, meterRegistry.counter("verse.llm.routing.responses.binding",
                "action", "record", "outcome", "redis_error").count());

        // 上游 404 清理绑定并打点 upstream_404；非强绑定计划与异常均安全忽略
        RequestProfile profile = new RequestFeatureExtractor().extract(
                "{\"model\":\"auto\",\"previous_response_id\":\"resp_404\",\"input\":\"hi\"}",
                ModelOperation.RESPONSES);
        RoutingPlan pinnedPlan = new RoutingPlan(
                "auto", com.yonagi.verse.modules.llm.domain.routing.RouteStrategy.BALANCED,
                com.yonagi.verse.modules.llm.domain.routing.RouteStrategy.BALANCED.defaultWeights(),
                l1Assessment(), profile, RoutePolicyConfig.defaultConfig(true), List.of(), List.of(),
                1L, null, true, true,
                new SessionIdentity(SessionIdentity.Source.PREVIOUS_RESPONSE_ID, "resp_404", false),
                null, null, 0.0D, 0L, false);
        RoutingPlan unpinnedPlan = new RoutingPlan(
                "auto", com.yonagi.verse.modules.llm.domain.routing.RouteStrategy.BALANCED,
                com.yonagi.verse.modules.llm.domain.routing.RouteStrategy.BALANCED.defaultWeights(),
                l1Assessment(), profile, RoutePolicyConfig.defaultConfig(true), List.of(), List.of(),
                1L, null, false);
        bindingRouter.onUpstream404(ctx, tenant, unpinnedPlan);
        verify(stickinessStore, never()).deleteResponsesBinding(anyLong(), anyLong(), any());

        bindingRouter.onUpstream404(ctx, tenant, pinnedPlan);
        verify(stickinessStore).deleteResponsesBinding(10L, 99L, "resp_404");
        assertEquals(1.0D, meterRegistry.counter("verse.llm.routing.responses.binding",
                "action", "lookup", "outcome", "upstream_404").count());

        // Redis 删绑异常静默忽略，不干扰主失败链路
        org.mockito.Mockito.doThrow(new RuntimeException("redis err"))
                .when(stickinessStore).deleteResponsesBinding(10L, 99L, "resp_404");
        bindingRouter.onUpstream404(ctx, tenant, pinnedPlan);

        // 429 冷却默认秒数与自然分钟剩余秒数边界
        assertEquals(20L, bindingRouter.defaultRateLimitCooldownSeconds());
        assertEquals(60L, ResponsesBindingRouter.currentMinuteRemainingSeconds(Instant.parse("2026-12-31T10:00:00Z")));
        assertEquals(1L, ResponsesBindingRouter.currentMinuteRemainingSeconds(Instant.parse("2026-12-31T10:00:59Z")));
        assertEquals(20L, ResponsesBindingRouter.currentMinuteRemainingSeconds(Instant.parse("2026-12-31T10:00:40Z")));
    }

    private ComplexityAssessment l1Assessment() {
        return new ComplexityAssessment(ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.9D, false);
    }

    private static TenantSnapshot tenant(Long id) {
        return new TenantSnapshot(id, "t-" + id, "TEAM", TenantPlanTier.STANDARD,
                1L, 1L, 1, 600, 100_000, 1, 1, 1);
    }

    private static CandidateRuntimeSnapshot runtime(Long id, boolean cbOpen, long cooldownMs,
                                                    CooldownReason reason, boolean rateSaturated) {
        return new CandidateRuntimeSnapshot(id, cbOpen, cooldownMs, 500.0D, 1_000.0D, 5, 1.0D,
                rateSaturated ? 0.0D : 1.0D, 1.0D, rateSaturated, false, PricingSnapshot.unpriced(), 5, reason);
    }
}
