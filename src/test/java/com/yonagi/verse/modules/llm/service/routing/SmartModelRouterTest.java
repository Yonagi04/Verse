package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.HeuristicComplexityClassifier;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestFeatureExtractor;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRoutePolicyMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.routing.ModelCatalogRegistry;
import com.yonagi.verse.modules.llm.infra.routing.ModelRuntimeMetricsTracker;
import com.yonagi.verse.modules.llm.service.DefaultLlmForwardService;
import com.yonagi.verse.modules.llm.service.LlmJsonForwardOrchestrator;
import com.yonagi.verse.modules.llm.service.LlmMediaForwardOrchestrator;
import com.yonagi.verse.modules.llm.service.LlmStreamForwardOrchestrator;
import com.yonagi.verse.modules.llm.service.OpenAiModelListCacheReader;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricePeriodType;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SmartModelRouterTest {

    private LlmRoutingProperties properties;
    private RouteCandidateCacheReader cacheReader;
    private LlmServiceMapper serviceMapper;
    private PricingResolver pricingResolver;
    private CircuitBreaker circuitBreaker;
    private RateLimiter rateLimiter;
    private InvocationBudgetPort budgetPort;
    private ModelRuntimeMetricsTracker metricsTracker;
    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private SmartModelRouter router;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        properties = new LlmRoutingProperties();
        cacheReader = mock(RouteCandidateCacheReader.class);
        serviceMapper = mock(LlmServiceMapper.class);
        pricingResolver = mock(PricingResolver.class);
        circuitBreaker = mock(CircuitBreaker.class);
        rateLimiter = mock(RateLimiter.class);
        budgetPort = mock(InvocationBudgetPort.class);
        metricsTracker = new ModelRuntimeMetricsTracker(properties, null);
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        router = new SmartModelRouter(
                properties,
                cacheReader,
                serviceMapper,
                new RequestFeatureExtractor(),
                new HeuristicComplexityClassifier(),
                new HardConstraintFilter(),
                new ModelCapabilityProfileResolver(new ModelCatalogRegistry()),
                new MultiObjectiveRouteScorer(),
                pricingResolver,
                circuitBreaker,
                rateLimiter,
                budgetPort,
                metricsTracker,
                redis);
    }

    @Test
    void enforcesPlanEntitlementGlobalKillSwitchOperationAndTenantDisabled() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        String body = "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";

        // 1. FREE 团队租户拒绝 403 A001809
        TenantSnapshot freeTeam = tenant(10L, "TEAM", TenantPlanTier.FREE);
        ClientException freeEx = assertThrows(ClientException.class, () -> router.plan(
                ctx, freeTeam, ModelOperation.CHAT_COMPLETIONS, body, "auto",
                RouteRequestOptions.EMPTY, Instant.now(), false));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), freeEx.getErrorCode());

        // 2. PERSONAL 租户永远强制 FREE，同样拒绝 A001809
        TenantSnapshot personal = tenant(11L, "PERSONAL", TenantPlanTier.PREMIUM);
        ClientException personalEx = assertThrows(ClientException.class, () -> router.plan(
                ctx, personal, ModelOperation.CHAT_COMPLETIONS, body, "auto",
                RouteRequestOptions.EMPTY, Instant.now(), false));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), personalEx.getErrorCode());

        // 3. 非 Chat/Responses 操作直接拒绝 400 A000807
        TenantSnapshot standard = tenant(10L, "TEAM", TenantPlanTier.STANDARD);
        ClientException opEx = assertThrows(ClientException.class, () -> router.plan(
                ctx, standard, ModelOperation.EMBEDDINGS, "{\"model\":\"auto\",\"input\":\"hi\"}", "auto",
                RouteRequestOptions.EMPTY, Instant.now(), false));
        assertEquals(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED.code(), opEx.getErrorCode());

        // 4. 全局紧急总开关关闭 -> 503 B000801
        properties.setEnabled(false);
        ClientException killEx = assertThrows(ClientException.class, () -> router.plan(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS, body, "auto",
                RouteRequestOptions.EMPTY, Instant.now(), false));
        assertEquals(LlmForwardErrorCodeEnum.ROUTER_FAILED.code(), killEx.getErrorCode());
        properties.setEnabled(true);

        // 5. 租户显式关闭智能路由 -> 400 A000810
        LlmRoutePolicyDO disabledPolicy = new LlmRoutePolicyDO();
        disabledPolicy.setEnabled(0);
        disabledPolicy.setDefaultStrategy("BALANCED");
        when(cacheReader.loadPolicy(10L)).thenReturn(disabledPolicy);
        ClientException disabledEx = assertThrows(ClientException.class, () -> router.plan(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS, body, "auto",
                RouteRequestOptions.EMPTY, Instant.now(), false));
        assertEquals(LlmForwardErrorCodeEnum.SMART_ROUTING_DISABLED.code(), disabledEx.getErrorCode());
    }

    @Test
    void defaultsToEnabledBalancedForPaidTenantAndDistinguishes400Vs503() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot standard = tenant(10L, "TEAM", TenantPlanTier.STANDARD);
        LlmServiceDO mini = service(101L, 10L, "mini", "openai", "gpt-4o-mini");
        LlmServiceDO reasoner = service(102L, 10L, "r1", "deepseek", "deepseek-reasoner");

        when(cacheReader.loadPolicy(10L)).thenReturn(null);
        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(mini, List.of(), true),
                entry(reasoner, List.of("reasoning"), true)
        )));
        when(serviceMapper.selectCallableServiceIds(10L)).thenReturn(List.of(101L, 102L));
        when(pricingResolver.resolveBatch(eq(10L), anyCollection(), any())).thenReturn(Map.of(
                101L, tokenPrice("10", "40"),
                102L, tokenPrice("400", "1600")
        ));
        when(rateLimiter.peekModelUsage(anyList())).thenReturn(Map.of());
        when(budgetPort.findKnownUnavailableOrExhaustedModelIds(eq(10L), anyCollection())).thenReturn(Set.of());
        when(circuitBreaker.isOpen(anyString())).thenReturn(false);

        // 1. 简单问题默认启用 BALANCED，选中低成本 mini
        RoutingPlan simplePlan = router.plan(ctx, standard, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}",
                "auto", RouteRequestOptions.EMPTY, Instant.now(), false);
        assertEquals(RouteStrategy.BALANCED, simplePlan.effectiveStrategy());
        assertEquals("mini", simplePlan.candidates().getFirst().service().getName());

        // 2. 复杂推理路由至高能力 deepseek-reasoner
        RoutingPlan hardPlan = router.plan(ctx, standard, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"reasoning_effort\":\"high\","
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"请用数学归纳法严格证明\"}]}",
                "auto", RouteRequestOptions.EMPTY, Instant.now(), false);
        assertEquals(ComplexityTier.L4_REASONING, hardPlan.assessment().tier());
        assertEquals("r1", hardPlan.candidates().getFirst().service().getName());

        // 3. 缺少静态能力标签（如图像理解）-> 400 A000807
        String visionReq = "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\","
                + "\"content\":[{\"type\":\"image_url\",\"image_url\":{\"url\":\"https://x/a.png\"}}]}]}";
        ClientException staticEx = assertThrows(ClientException.class, () -> router.plan(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS, visionReq,
                "auto", RouteRequestOptions.EMPTY, Instant.now(), false));
        assertEquals(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED.code(), staticEx.getErrorCode());

        // 4. 能力兼容但全部候选熔断或预算耗尽 -> 503 B000801
        when(circuitBreaker.isOpen("101")).thenReturn(true);
        when(budgetPort.findKnownUnavailableOrExhaustedModelIds(eq(10L), anyCollection())).thenReturn(Set.of(102L));
        ClientException runtimeEx = assertThrows(ClientException.class, () -> router.plan(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}",
                "auto", RouteRequestOptions.EMPTY, Instant.now(), false));
        assertEquals(LlmForwardErrorCodeEnum.ROUTER_FAILED.code(), runtimeEx.getErrorCode());
    }

    @Test
    void sessionStickinessHitsSameTierBreaksOnEscalationAndDegradesGracefullyOnRedisError() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot standard = tenant(10L, "TEAM", TenantPlanTier.STANDARD);
        LlmServiceDO m1 = service(101L, 10L, "m1", "openai", "gpt-4o-mini");
        LlmServiceDO m2 = service(102L, 10L, "m2", "openai", "gpt-4o-mini");

        when(cacheReader.loadPolicy(10L)).thenReturn(null);
        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(m1, List.of(), true),
                entry(m2, List.of(), true)
        )));
        when(serviceMapper.selectCallableServiceIds(10L)).thenReturn(List.of(101L, 102L));
        when(pricingResolver.resolveBatch(eq(10L), anyCollection(), any())).thenReturn(Map.of());
        when(rateLimiter.peekModelUsage(anyList())).thenThrow(new RuntimeException("redis down"));
        when(budgetPort.findKnownUnavailableOrExhaustedModelIds(eq(10L), anyCollection())).thenReturn(Set.of());
        when(circuitBreaker.isOpen(anyString())).thenReturn(false);

        // 粘性命中 m2 且 rateLimiter Redis 故障自动降级
        when(valueOps.get(anyString())).thenReturn("102:1");
        RoutingPlan stickyPlan = router.plan(ctx, standard, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                "auto", RouteRequestOptions.of(null, "sess-1"), Instant.now(), false);
        assertEquals(102L, stickyPlan.candidates().getFirst().service().getServiceId());
        assertTrue(stickyPlan.stickyHit());

        // 复杂度跃升 >= 2 档（L1 -> L4）时主动打破粘性
        RoutingPlan brokenPlan = router.plan(ctx, standard, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"reasoning_effort\":\"high\","
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"证明定理\"}]}",
                "auto", RouteRequestOptions.of(null, "sess-1"), Instant.now(), false);
        assertFalse(brokenPlan.stickyHit());
        assertEquals(101L, brokenPlan.candidates().getFirst().service().getServiceId());

        // Redis 粘性读取异常也不中断主链路
        when(valueOps.get(anyString())).thenThrow(new RuntimeException("redis timeout"));
        RoutingPlan degraded = router.plan(ctx, standard, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                "auto", RouteRequestOptions.of(null, "sess-1"), Instant.now(), false);
        assertFalse(degraded.candidates().isEmpty());
    }

    @Test
    void listModelsExposesAutoAliasesDynamicallyOnlyWhenEligible() {
        OpenAiModelListCacheReader listCacheReader = mock(OpenAiModelListCacheReader.class);
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
        DefaultLlmForwardService forwardService = new DefaultLlmForwardService(
                mock(LlmJsonForwardOrchestrator.class),
                mock(LlmStreamForwardOrchestrator.class),
                mock(LlmMediaForwardOrchestrator.class),
                serviceMapper);
        forwardService.setModelListCacheReader(listCacheReader);
        forwardService.setTenantAccess(tenantAccess);
        forwardService.setSmartModelRouter(router);

        LlmServiceDO m1 = service(101L, 10L, "gpt-4o-mini", "openai", "gpt-4o-mini");
        when(listCacheReader.listEnabledServiceNames(10L)).thenReturn(List.of("gpt-4o-mini"));
        when(cacheReader.loadPolicy(10L)).thenReturn(null);
        when(cacheReader.loadCandidatePool(10L)).thenReturn(
                new RouteCandidateCacheReader.CachedCandidatePool(List.of(entry(m1, List.of(), true))));
        when(serviceMapper.selectCallableServiceIds(10L)).thenReturn(List.of(101L));

        // 1. FREE 租户绝不暴露 auto 别名
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(tenant(10L, "TEAM", TenantPlanTier.FREE));
        assertEquals(List.of("gpt-4o-mini"), forwardService.listModels(10L));

        // 2. STANDARD 租户且有合规候选时头部暴露 5 个 auto 别名
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(tenant(10L, "TEAM", TenantPlanTier.STANDARD));
        List<String> stdModels = forwardService.listModels(10L);
        assertTrue(stdModels.containsAll(List.of("auto", "auto:balanced", "auto:cost", "auto:quality", "auto:speed")));
        assertTrue(stdModels.contains("gpt-4o-mini"));

        // 3. 全局总开关关闭后即时停止暴露（不受 4 小时模型列表缓存污染）
        properties.setEnabled(false);
        assertEquals(List.of("gpt-4o-mini"), forwardService.listModels(10L));
    }

    @Test
    void shadowCoordinatorSkipsNonShadowAndFreeTenantsWithZeroRouterCalls() {
        LlmRoutePolicyMapper policyMapper = mock(LlmRoutePolicyMapper.class);
        SmartModelRouter mockRouter = mock(SmartModelRouter.class);
        LlmRoutingShadowCoordinator coordinator = new LlmRoutingShadowCoordinator(properties, policyMapper, mockRouter);
        try {
            UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
            // 未开启影子租户直接跳过
            coordinator.maybeSubmitShadow(ctx, tenant(10L, "TEAM", TenantPlanTier.STANDARD),
                    ModelOperation.CHAT_COMPLETIONS, "{\"model\":\"m1\"}", "m1", "req-1", Instant.now());
            // 即使内存有记录，FREE 租户也直接跳过
            coordinator.updateLocalTenantState(10L, true);
            coordinator.maybeSubmitShadow(ctx, tenant(10L, "TEAM", TenantPlanTier.FREE),
                    ModelOperation.CHAT_COMPLETIONS, "{\"model\":\"m1\"}", "m1", "req-2", Instant.now());
            verify(mockRouter, never()).evaluateShadowComparison(any(), any(), any(), any(), any(), any());

            // refreshShadowTenants + 采样率 1.0 时异步执行只读影子评估
            properties.getShadow().setSampleRate(1.0D);
            when(policyMapper.selectShadowEnabledTenantIds(anyInt())).thenReturn(List.of(10L));
            coordinator.refreshShadowTenants();
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            when(mockRouter.evaluateShadowComparison(any(), any(), eq(ModelOperation.CHAT_COMPLETIONS),
                    anyString(), any(), any()))
                    .thenAnswer(inv -> {
                        latch.countDown();
                        throw new RuntimeException("shadow ignore");
                    });
            coordinator.maybeSubmitShadow(ctx, tenant(10L, "TEAM", TenantPlanTier.STANDARD),
                    ModelOperation.CHAT_COMPLETIONS, "{\"model\":\"m1\"}", "m1", "req-3", Instant.now());
            assertTrue(latch.await(2, java.util.concurrent.TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            coordinator.shutdown();
        }
    }

    @Test
    void simulatePolicyConfigMappingStickinessWriteAndModelRateSaturation() {
        TenantSnapshot standard = tenant(10L, "TEAM", TenantPlanTier.STANDARD);
        LlmServiceDO m1 = service(101L, 10L, "m1-sat", "openai", "gpt-4o-mini");
        m1.setRateLimitRpm(10);
        m1.setRateLimitTpm(1000);
        LlmServiceDO m2 = service(102L, 10L, "m2-ok", "openai", "gpt-4o");
        m2.setRateLimitRpm(100);
        m2.setRateLimitTpm(100_000);

        LlmRoutePolicyDO customRow = new LlmRoutePolicyDO();
        customRow.setEnabled(1);
        customRow.setDefaultStrategy("QUALITY_FIRST");
        customRow.setWeightCapability(50);
        customRow.setWeightCost(20);
        customRow.setWeightLatency(15);
        customRow.setWeightAvailability(15);
        customRow.setSessionStickinessEnabled(1);
        customRow.setStickinessTtlSeconds(3600);
        customRow.setMaxFailoverAttempts(4);
        customRow.setUnpricedModelPolicy("PENALIZE");
        customRow.setShadowModeEnabled(1);
        customRow.setVersion(5L);

        when(cacheReader.loadPolicy(10L)).thenReturn(customRow);
        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(m1, List.of(), true),
                entry(m2, List.of(), true)
        )));
        when(serviceMapper.selectCallableServiceIds(10L)).thenReturn(List.of(101L, 102L));
        when(pricingResolver.resolveBatch(eq(10L), anyCollection(), any())).thenReturn(Map.of(
                101L, tokenPrice("10", "20"),
                102L, tokenPrice("100", "200")
        ));
        when(rateLimiter.peekModelUsage(anyList())).thenReturn(Map.of(
                101L, new RateLimiter.ModelRateUsage(10L, 100L), // RPM 已满载
                102L, new RateLimiter.ModelRateUsage(2L, 500L)
        ));
        when(budgetPort.findKnownUnavailableOrExhaustedModelIds(eq(10L), anyCollection())).thenReturn(Set.of());
        when(circuitBreaker.isOpen(anyString())).thenReturn(false);

        SmartModelRouter.SimulationOutcome sim = router.simulate(
                standard, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                null, Instant.now());
        assertEquals(RouteStrategy.QUALITY_FIRST, sim.effectiveStrategy());
        assertEquals(50, sim.effectiveWeights().capability());
        assertEquals(1, sim.rankedCandidates().size());
        assertEquals(102L, sim.rankedCandidates().getFirst().service().getServiceId());
        assertTrue(sim.rejectedCandidates().stream()
                .anyMatch(r -> r.serviceId().equals(101L) && "MODEL_RATE_LIMIT_SATURATED".equals(r.reason())));

        // 写粘性成功与 Redis 异常降级
        router.recordSessionStickiness(10L, 99L, "sess-ok", 102L, ComplexityTier.L2_MODERATE, sim.policy());
        verify(valueOps).set(anyString(), eq("102:2"), eq(3600L), eq(java.util.concurrent.TimeUnit.SECONDS));

        // shadowReadOnly 模式跳过实时 DB 可用性与预算查询
        RoutingPlan shadowPlan = router.plan(
                new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L),
                standard, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "auto", RouteRequestOptions.EMPTY, Instant.now(), true);
        assertEquals(2, shadowPlan.candidates().size());

        // L4 模拟诊断必须在 rejectedCandidates 中显式呈现 BELOW_QUALITY_GATE
        LlmServiceDO r1 = service(103L, 10L, "r1", "deepseek", "deepseek-reasoner");
        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(m2, List.of(), true),
                entry(r1, List.of("reasoning"), true)
        )));
        when(serviceMapper.selectCallableServiceIds(10L)).thenReturn(List.of(102L, 103L));
        when(rateLimiter.peekModelUsage(anyList())).thenReturn(Map.of());
        SmartModelRouter.SimulationOutcome l4Sim = router.simulate(
                standard, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"reasoning_effort\":\"high\","
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"请证明定理\"}]}",
                null, Instant.now());
        assertEquals(1, l4Sim.rankedCandidates().size());
        assertTrue(l4Sim.rejectedCandidates().stream()
                .anyMatch(r -> r.serviceId().equals(102L)
                        && com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer.REASON_BELOW_QUALITY_GATE.equals(r.reason())));
    }

    @Test
    void planForPlaygroundReturnsA001008WhenEligibleCandidatesAllRejectedByContextWindow() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L);
        TenantSnapshot standard = tenant(10L, "TEAM", TenantPlanTier.STANDARD);
        LlmServiceDO shortCtx = service(201L, 10L, "short-ctx", "openai", "gpt-4o-mini");
        shortCtx.setContextWindow(128L);
        LlmServiceDO optedOut = service(202L, 10L, "opted-out", "openai", "gpt-4o");

        when(cacheReader.loadPolicy(10L)).thenReturn(null);
        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(shortCtx, List.of(), true),
                entry(optedOut, List.of(), false)
        )));
        when(serviceMapper.selectCallableServiceIds(10L)).thenReturn(List.of(201L, 202L));
        when(pricingResolver.resolveBatch(eq(10L), anyCollection(), any())).thenReturn(Map.of());
        when(rateLimiter.peekModelUsage(anyList())).thenReturn(Map.of());
        when(budgetPort.findKnownUnavailableOrExhaustedModelIds(eq(10L), anyCollection())).thenReturn(Set.of());
        when(circuitBreaker.isOpen(anyString())).thenReturn(false);

        String longBody = "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\""
                + "中".repeat(400) + "\"}]}";
        ClientException ctxEx = assertThrows(ClientException.class,
                () -> router.planForPlayground(ctx, standard, longBody, "auto", Instant.now()));
        assertEquals("A001008", ctxEx.getErrorCode());

        // 若池中无任何参与 auto 的候选，不因上下文超限淘汰，仍返回 A000807（CAPABILITY_UNSUPPORTED）
        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(optedOut, List.of(), false)
        )));
        when(serviceMapper.selectCallableServiceIds(10L)).thenReturn(List.of(202L));
        ClientException capEx = assertThrows(ClientException.class,
                () -> router.planForPlayground(ctx, standard, longBody, "auto", Instant.now()));
        assertEquals(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED.code(), capEx.getErrorCode());
    }

    @Test
    void evaluateShadowComparisonReusesShadowCostWhenMatchedAndResolvesActualCostWhenDiverged() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot standard = tenant(10L, "TEAM", TenantPlanTier.STANDARD);
        LlmServiceDO cheap = service(301L, 10L, "cheap-mini", "openai", "gpt-4o-mini");
        LlmServiceDO pricey = service(302L, 10L, "pricey-pro", "anthropic", "claude-sonnet");

        when(cacheReader.loadPolicy(10L)).thenReturn(null);
        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(cheap, List.of(), true),
                entry(pricey, List.of(), true)
        )));
        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(pricingResolver.resolveBatch(eq(10L), anyCollection(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            java.util.Collection<Long> ids = inv.getArgument(1);
            Map<Long, PricingSnapshot> map = new java.util.HashMap<>();
            if (ids.contains(301L)) {
                map.put(301L, tokenPrice("10", "20"));
            }
            if (ids.contains(302L)) {
                map.put(302L, tokenPrice("1000", "3000"));
            }
            return map;
        });

        String body = "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}";
        Instant now = Instant.parse("2026-12-31T10:00:00Z");

        // 1. 实际模型与影子推荐模型不同（actual=302 pricey, shadow=301 cheap）-> 同口径计算双边费用且 actual > shadow
        SmartModelRouter.ShadowComparisonOutcome diverged = router.evaluateShadowComparison(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS, body, 302L, now);
        assertEquals(301L, diverged.shadowPlan().candidates().getFirst().service().getServiceId());
        assertNotNull(diverged.shadowEstimatedCostFen());
        assertNotNull(diverged.actualEstimatedCostFen());
        assertTrue(diverged.actualEstimatedCostFen() > diverged.shadowEstimatedCostFen());

        // 2. 实际模型与影子推荐模型一致（actual=301）-> 直接复用影子费用，无需为 301L 再次单查定价
        org.mockito.Mockito.clearInvocations(pricingResolver);
        SmartModelRouter.ShadowComparisonOutcome matched = router.evaluateShadowComparison(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS, body, 301L, now);
        assertEquals(matched.shadowEstimatedCostFen(), matched.actualEstimatedCostFen());
        verify(pricingResolver, never()).resolveBatch(eq(10L), eq(List.of(301L)), any());
    }

    @Test
    void shadowCoordinatorSevenArgOverloadSkipsStatsStoreWhenActualServiceIdIsNull() throws InterruptedException {
        LlmRoutePolicyMapper policyMapper = mock(LlmRoutePolicyMapper.class);
        SmartModelRouter mockRouter = mock(SmartModelRouter.class);
        com.yonagi.verse.modules.llm.infra.routing.LlmRoutingShadowStatsStore statsStore =
                mock(com.yonagi.verse.modules.llm.infra.routing.LlmRoutingShadowStatsStore.class);
        properties.getShadow().setSampleRate(1.0D);
        LlmRoutingShadowCoordinator coordinator = new LlmRoutingShadowCoordinator(properties, policyMapper, mockRouter);
        coordinator.setShadowStatsStore(statsStore);
        try {
            coordinator.updateLocalTenantState(10L, true);
            LlmServiceDO shadowSvc = service(301L, 10L, "cheap-mini", "openai", "gpt-4o-mini");
            RouteCandidateDescriptor desc = new RouteCandidateDescriptor(
                    301L, "cheap-mini", "openai", "gpt-4o-mini", null, 128_000L, 8192L, null, null,
                    Map.of(ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT),
                    Set.of(), true, null, null, null, null, 0);
            var scored = new com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer.ScoredCandidate(
                    desc, new com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfile(2, 80, 80, 80, 80, 0, "CATALOG"),
                    80D, 0.1D, false, 0.8D, 0.9D, 0.9D, 1.0D, 0D, 0.9D, false, false);
            RoutingPlan shadowPlan = new RoutingPlan(
                    "auto", RouteStrategy.BALANCED, RouteStrategy.BALANCED.defaultWeights(),
                    new ComplexityAssessment(ComplexityTier.L1_SIMPLE, com.yonagi.verse.modules.llm.domain.routing.TaskDomain.GENERAL, 10, 0.9D, false),
                    new RequestFeatureExtractor().extract("{\"model\":\"m1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                            ModelOperation.CHAT_COMPLETIONS),
                    RoutePolicyConfig.defaultConfig(true),
                    List.of(new RoutingPlan.PlannedCandidate(shadowSvc, UpstreamProtocol.OPENAI_COMPAT, scored)),
                    List.of(), 2L, null, false);

            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            when(mockRouter.evaluateShadowComparison(any(), any(), eq(ModelOperation.CHAT_COMPLETIONS),
                    anyString(), eq(null), any()))
                    .thenAnswer(inv -> {
                        done.countDown();
                        return new SmartModelRouter.ShadowComparisonOutcome(shadowPlan, null, 0.1D);
                    });

            coordinator.maybeSubmitShadow(
                    new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L),
                    tenant(10L, "TEAM", TenantPlanTier.STANDARD),
                    ModelOperation.CHAT_COMPLETIONS,
                    "{\"model\":\"m1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    "m1", "req-7arg", Instant.now());
            assertTrue(done.await(2, java.util.concurrent.TimeUnit.SECONDS));
            // 等待异步线程跑完 runShadowEvaluation 剩余几行再校验绝未写入 statsStore
            Thread.sleep(50L);
            verify(statsStore, never()).recordSample(any(), any(), any(), any(), any(), anyLong(), any(), any());
        } finally {
            coordinator.shutdown();
        }
    }

    @Test
    void namedRouteGroupsEnforceThreeLevelSwitchesExplicitPoolAndStickyIsolation() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot standard = tenant(10L, "TEAM", TenantPlanTier.STANDARD);
        Instant now = Instant.now();

        LlmServiceDO cheapMini = service(401L, 10L, "cheap-mini", "openai", "gpt-4o-mini");
        LlmServiceDO flagshipCoder = service(402L, 10L, "claude-sonnet-4", "anthropic", "claude-sonnet-4");
        // flagshipCoder 关闭全局 participateInAuto=false，但显式加入 auto:coding
        when(cacheReader.loadCandidatePool(10L)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(cheapMini, List.of(), true),
                entry(flagshipCoder, List.of(), false)
        )));
        when(serviceMapper.selectCallableServiceIds(10L)).thenReturn(List.of(401L, 402L));
        when(pricingResolver.resolveBatch(eq(10L), anyCollection(), any())).thenReturn(Map.of(
                401L, tokenPrice("10", "30"),
                402L, tokenPrice("300", "1500")
        ));

        LlmRoutePolicyDO defaultRow = new LlmRoutePolicyDO();
        defaultRow.setPolicyId(1L);
        defaultRow.setTenantId(10L);
        defaultRow.setRouteAlias("auto");
        defaultRow.setEnabled(1);
        defaultRow.setDefaultGroupEnabled(0); // 关闭默认 auto 组
        defaultRow.setDefaultStrategy("BALANCED");
        defaultRow.setSessionStickinessEnabled(1);
        defaultRow.setStickinessTtlSeconds(1800);
        defaultRow.setMaxFailoverAttempts(3);
        defaultRow.setUnpricedModelPolicy("MEDIAN_FALLBACK");

        LlmRoutePolicyDO codingRow = new LlmRoutePolicyDO();
        codingRow.setPolicyId(2L);
        codingRow.setTenantId(10L);
        codingRow.setRouteAlias("auto:coding");
        codingRow.setDisplayName("代码旗舰池");
        codingRow.setEnabled(1);
        codingRow.setDefaultStrategy("QUALITY_FIRST");
        codingRow.setMinQualityTier("L3_COMPLEX");
        codingRow.setSessionStickinessEnabled(1);
        codingRow.setStickinessTtlSeconds(1800);
        codingRow.setMaxFailoverAttempts(3);
        codingRow.setUnpricedModelPolicy("MEDIAN_FALLBACK");

        LlmRoutePolicyDO disabledGroupRow = new LlmRoutePolicyDO();
        disabledGroupRow.setPolicyId(3L);
        disabledGroupRow.setTenantId(10L);
        disabledGroupRow.setRouteAlias("auto:support");
        disabledGroupRow.setDisplayName("客服池");
        disabledGroupRow.setEnabled(0);
        disabledGroupRow.setDefaultStrategy("COST_FIRST");
        disabledGroupRow.setSessionStickinessEnabled(1);
        disabledGroupRow.setStickinessTtlSeconds(1800);
        disabledGroupRow.setMaxFailoverAttempts(3);
        disabledGroupRow.setUnpricedModelPolicy("MEDIAN_FALLBACK");

        when(cacheReader.loadRoutePolicies(10L)).thenReturn(new RouteCandidateCacheReader.CachedRoutePolicies(List.of(
                new RouteCandidateCacheReader.CachedRouteGroupEntry(defaultRow, List.of()),
                new RouteCandidateCacheReader.CachedRouteGroupEntry(codingRow, List.of(402L)),
                new RouteCandidateCacheReader.CachedRouteGroupEntry(disabledGroupRow, List.of(401L))
        )));

        String simpleBody = "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}";

        // 1. 默认 auto 组关闭 -> auto / auto:cost 被拒 A000813，但已启用的自定义组 auto:coding 正常工作！
        ClientException defaultDisabled = assertThrows(ClientException.class, () -> router.plan(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS, simpleBody, "auto",
                RouteRequestOptions.EMPTY, now, false));
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_GROUP_DISABLED.code(), defaultDisabled.getErrorCode());

        // auto:coding 忽略 flagshipCoder 的 participateInAuto=false，且支持 X-Verse-Route-Strategy 覆盖（严格限定池内 402L）
        RoutingPlan codingPlan = router.plan(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS, simpleBody, "auto:coding",
                RouteRequestOptions.of("COST_FIRST", "sess-shared"), now, false);
        assertEquals("auto:coding", codingPlan.requestedModel());
        assertEquals(RouteStrategy.COST_FIRST, codingPlan.effectiveStrategy());
        assertEquals(1, codingPlan.candidates().size());
        assertEquals(402L, codingPlan.candidates().getFirst().service().getServiceId());
        assertEquals("auto:coding", codingPlan.headersFor(codingPlan.candidates().getFirst(), 1).requestedModel());

        // 会话粘性 key 必须包含 routeAlias slug 维度（:coding:）而非默认组 :default:，防止跨组串池
        org.mockito.ArgumentCaptor<String> stickyKeyCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(valueOps).get(stickyKeyCaptor.capture());
        assertTrue(stickyKeyCaptor.getValue().contains(":coding:"));
        assertFalse(stickyKeyCaptor.getValue().contains(":default:"));

        // OpenAI /models 仅透出已启用的 auto:coding（不透出已关闭的默认 auto 与已停用的 auto:support）
        assertEquals(List.of("auto:coding"), router.listExposedOpenAiAliases(10L, standard));

        // 2. 不存在的自定义组 -> A000812；已停用的自定义组 -> A000813
        ClientException notFound = assertThrows(ClientException.class, () -> router.plan(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS, simpleBody, "auto:nonexistent",
                RouteRequestOptions.EMPTY, now, false));
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_GROUP_NOT_FOUND.code(), notFound.getErrorCode());

        ClientException supportDisabled = assertThrows(ClientException.class, () -> router.plan(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS, simpleBody, "auto:support",
                RouteRequestOptions.EMPTY, now, false));
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_GROUP_DISABLED.code(), supportDisabled.getErrorCode());

        // 3. 关闭租户级智能路由总开关（defaultRow.enabled = 0）-> 默认组与自定义组全部不可用（A000810），/models 返回空
        defaultRow.setEnabled(0);
        defaultRow.setDefaultGroupEnabled(1);
        ClientException masterDisabled = assertThrows(ClientException.class, () -> router.plan(
                ctx, standard, ModelOperation.CHAT_COMPLETIONS, simpleBody, "auto:coding",
                RouteRequestOptions.EMPTY, now, false));
        assertEquals(LlmForwardErrorCodeEnum.SMART_ROUTING_DISABLED.code(), masterDisabled.getErrorCode());
        assertTrue(router.listExposedOpenAiAliases(10L, standard).isEmpty());
    }

    private TenantSnapshot tenant(Long id, String type, TenantPlanTier tier) {
        return new TenantSnapshot(id, "t-" + id, type, tier, 1L, 1L, 1, 600, 100_000, 1, 1, 1);
    }

    private LlmServiceDO service(Long id, Long tenantId, String alias, String provider, String modelName) {
        LlmServiceDO s = LlmServiceDO.builder()
                .serviceId(id).tenantId(tenantId).name(alias).provider(provider)
                .modelName(modelName).status(1).contextWindow(128_000L).maxOutputTokens(8192L).build();
        s.setDelFlag(0);
        return s;
    }

    private RouteCandidateCacheReader.CachedCandidateEntry entry(LlmServiceDO service,
                                                                 List<String> tags,
                                                                 boolean participate) {
        return new RouteCandidateCacheReader.CachedCandidateEntry(
                service,
                List.of(new RouteCandidateCacheReader.OperationBinding(
                        ModelOperation.CHAT_COMPLETIONS.name(), UpstreamProtocol.OPENAI_COMPAT.name())),
                tags, participate, null, null, null, null, 0);
    }

    private PricingSnapshot tokenPrice(String inFen, String outFen) {
        return new PricingSnapshot(1L, BillingMode.TOKEN, "CNY", PricePeriodType.BASE, null,
                new BigDecimal(inFen), new BigDecimal(inFen), new BigDecimal(outFen), null,
                Instant.parse("2026-01-01T00:00:00Z"), null);
    }
}
