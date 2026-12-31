package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO.Hit;
import com.yonagi.verse.modules.llm.api.ChatMessage;
import com.yonagi.verse.modules.llm.api.CostBudgetDecision;
import com.yonagi.verse.modules.llm.api.CostLimitExceededException;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.PlaygroundAutoStreamResult;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfile;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.RouteWeights;
import com.yonagi.verse.modules.llm.domain.routing.TaskDomain;
import com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy;
import com.yonagi.verse.modules.llm.infra.config.LlmUpstreamProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.provider.ProviderAdapter;
import com.yonagi.verse.modules.llm.service.ForwardContext;
import com.yonagi.verse.modules.llm.service.LlmForwardGuard;
import com.yonagi.verse.modules.llm.service.LlmStreamForwardOrchestrator;
import com.yonagi.verse.modules.llm.service.LlmUsageAuditPublisher;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.usage.api.UsageNormalizerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmStreamForwardOrchestratorPlaygroundAutoTest {

    private ModelResolver modelResolver;
    private LlmServiceMapper serviceMapper;
    private ProviderAdapter providerAdapter;
    private CircuitBreaker circuitBreaker;
    private RateLimiter rateLimiter;
    private LlmUpstreamProperties upstreamProperties;
    private UsageNormalizerRegistry usageNormalizerRegistry;
    private InvocationBudgetPort budgetPort;
    private LlmForwardGuard guard;
    private LlmUsageAuditPublisher usageAuditPublisher;
    private SmartModelRouter smartModelRouter;
    private LlmStreamForwardOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        modelResolver = mock(ModelResolver.class);
        serviceMapper = mock(LlmServiceMapper.class);
        providerAdapter = mock(ProviderAdapter.class);
        circuitBreaker = mock(CircuitBreaker.class);
        rateLimiter = mock(RateLimiter.class);
        upstreamProperties = new LlmUpstreamProperties();
        usageNormalizerRegistry = mock(UsageNormalizerRegistry.class);
        budgetPort = mock(InvocationBudgetPort.class);
        guard = mock(LlmForwardGuard.class);
        usageAuditPublisher = mock(LlmUsageAuditPublisher.class);
        smartModelRouter = mock(SmartModelRouter.class);

        orchestrator = new LlmStreamForwardOrchestrator(
                modelResolver, providerAdapter, serviceMapper, rateLimiter, circuitBreaker,
                usageNormalizerRegistry, budgetPort, upstreamProperties, guard, usageAuditPublisher);
        orchestrator.setSmartModelRouter(smartModelRouter);

        TenantSnapshot tenant = new TenantSnapshot(
                200L, "T", "TEAM", TenantPlanTier.STANDARD, 0L, 1L, 1, null, null, 1, 1, 1);
        when(guard.requireActiveTenant(200L)).thenReturn(tenant);
        when(guard.buildRateContext(any(), any(), any())).thenReturn(RateLimitContext.builder().tenantId(200L).build());
        when(guard.buildForwardContext(any(), any(), anyString(), any(), any()))
                .thenReturn(ForwardContext.builder().build());
        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);
        when(providerAdapter.stream(any())).thenReturn(Flux.empty());
    }

    @Test
    void prefiltersPlaygroundParamsAcrossFullPoolWithoutConsumingMaxFailoverAttempts() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(200L);
        // maxFailoverAttempts = 2，但前 3 个候选均不支持 temperature，第 4 个支持：全池预滤应选中第 4 个而非被 2 次截断。
        RoutingPlan.PlannedCandidate c1 = candidate(101L, "m1", null);
        RoutingPlan.PlannedCandidate c2 = candidate(102L, "m2", null);
        RoutingPlan.PlannedCandidate c3 = candidate(103L, "m3", null);
        RoutingPlan.PlannedCandidate c4 = candidate(104L, "m4",
                "{\"playground\":{\"system\":true,\"temperature\":{\"min\":0,\"max\":2}}}");
        when(smartModelRouter.planForPlayground(eq(ctx), any(), anyString(), eq("auto"), any()))
                .thenReturn(plan(2, List.of(c1, c2, c3, c4)));

        PlaygroundAutoStreamResult result = orchestrator.playgroundAutoChatStream(
                ctx, "auto",
                List.of(new ChatMessage("user", "你好")),
                Map.of("temperature", new BigDecimal("0.7")),
                "req-1", Instant.now());

        assertEquals(104L, result.decision().actualServiceId());
        assertEquals("m4", result.decision().actualModelAlias());
        assertEquals(3, result.decision().rejectedCount());
        assertEquals("SEMANTIC_HYBRID", result.decision().classificationSource());
        assertEquals(7L, result.decision().classifyLatencyMs());
        assertEquals(0.83D, result.decision().semanticTopSimilarity());
        assertEquals("日常寒暄", result.decision().semanticMatchedCategory());
        // topCandidates 仅来自通过工作台预滤的兼容候选，不含已被参数淘汰的 m1/m2/m3
        assertEquals(1, result.decision().topCandidates().size());
        assertEquals(104L, result.decision().topCandidates().getFirst().serviceId());
        assertEquals(true, result.decision().topCandidates().getFirst().selected());

        // 验证幂等 abandonIfUnsubscribed：多次调用仅执行 1 次 abandon
        result.abandonIfUnsubscribed().run();
        result.abandonIfUnsubscribed().run();
        verify(budgetPort, times(1)).abandon(ctx, "req-1");
    }

    @Test
    void topCandidatesKeepsTopThreeAndIncludesFailoverSelectedCandidate() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(200L);
        RoutingPlan.PlannedCandidate c1 = candidate(301L, "m1", null);
        RoutingPlan.PlannedCandidate c2 = candidate(302L, "m2", null);
        RoutingPlan.PlannedCandidate c3 = candidate(303L, "m3", null);
        RoutingPlan.PlannedCandidate c4 = candidate(304L, "m4", null);
        when(smartModelRouter.planForPlayground(eq(ctx), any(), anyString(), eq("auto"), any()))
                .thenReturn(plan(4, List.of(c1, c2, c3, c4)));
        when(circuitBreaker.isOpen("301")).thenReturn(true);
        when(circuitBreaker.isOpen("302")).thenReturn(true);
        when(circuitBreaker.isOpen("303")).thenReturn(true);
        when(circuitBreaker.isOpen("304")).thenReturn(false);

        PlaygroundAutoStreamResult result = orchestrator.playgroundAutoChatStream(
                ctx, "auto",
                List.of(new ChatMessage("user", "你好")),
                Map.of(),
                "req-top3", Instant.now());

        assertEquals(304L, result.decision().actualServiceId());
        assertEquals(4, result.decision().attemptIndex());
        assertEquals(3, result.decision().topCandidates().size());
        assertEquals(List.of(301L, 302L, 304L),
                result.decision().topCandidates().stream().map(c -> c.serviceId()).toList());
        assertEquals(List.of(false, false, true),
                result.decision().topCandidates().stream().map(c -> c.selected()).toList());
    }

    @Test
    void throwsA001014WhenAllCandidatesRejectPlaygroundParameters() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(200L);
        RoutingPlan.PlannedCandidate c1 = candidate(101L, "m1", null);
        when(smartModelRouter.planForPlayground(eq(ctx), any(), anyString(), eq("auto"), any()))
                .thenReturn(plan(3, List.of(c1)));

        ClientException ex = assertThrows(ClientException.class, () -> orchestrator.playgroundAutoChatStream(
                ctx, "auto",
                List.of(new ChatMessage("user", "你好")),
                Map.of("temperature", new BigDecimal("0.5")),
                "req-2", Instant.now()));
        assertEquals("A001014", ex.getErrorCode());
        verify(budgetPort, never()).begin(any(), anyLong(), anyString(), any(), any());
    }

    @Test
    void throwsA001008WhenCandidatesPassParametersButExceedContextWindow() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(200L);
        String tempCapable = "{\"playground\":{\"system\":true,\"temperature\":{\"min\":0,\"max\":2}}}";
        // 1. 全部候选参数兼容，仅因上下文窗口不足全部被淘汰 -> 必须返回 A001008（CONTEXT_LIMIT）而非 A001014
        RoutingPlan.PlannedCandidate shortCtx = candidate(105L, "m-short", tempCapable, 50L);
        when(smartModelRouter.planForPlayground(eq(ctx), any(), anyString(), eq("auto"), any()))
                .thenReturn(plan(3, List.of(shortCtx)));

        ClientException ex = assertThrows(ClientException.class, () -> orchestrator.playgroundAutoChatStream(
                ctx, "auto",
                List.of(new ChatMessage("user", "a".repeat(60))),
                Map.of("temperature", new BigDecimal("0.7")),
                "req-ctx-1", Instant.now()));
        assertEquals("A001008", ex.getErrorCode());
        assertEquals("模型上下文超限", ex.getErrorMessage());
        verify(budgetPort, never()).begin(any(), anyLong(), anyString(), any(), any());

        // 2. 混合淘汰：候选 1 参数不兼容，候选 2 参数兼容但上下文超限 -> 参数在池内有合法支持，主因为上下文超限，返回 A001008
        RoutingPlan.PlannedCandidate paramIncompatible = candidate(106L, "m-no-temp", null, 64000L);
        when(smartModelRouter.planForPlayground(eq(ctx), any(), anyString(), eq("auto"), any()))
                .thenReturn(plan(3, List.of(paramIncompatible, shortCtx)));

        ClientException mixedEx = assertThrows(ClientException.class, () -> orchestrator.playgroundAutoChatStream(
                ctx, "auto",
                List.of(new ChatMessage("user", "a".repeat(60))),
                Map.of("temperature", new BigDecimal("0.7")),
                "req-ctx-2", Instant.now()));
        assertEquals("A001008", mixedEx.getErrorCode());
        verify(budgetPort, never()).begin(any(), anyLong(), anyString(), any(), any());
    }

    @Test
    void prepareStreamModelBudgetLimitSwitchesCandidateWithoutCallingAbandon() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(200L);
        RoutingPlan.PlannedCandidate c1 = candidate(201L, "m1", null);
        RoutingPlan.PlannedCandidate c2 = candidate(202L, "m2", null);
        when(smartModelRouter.planForPlayground(eq(ctx), any(), anyString(), eq("auto"), any()))
                .thenReturn(plan(3, List.of(c1, c2)));

        Hit llmHit = new Hit("LLM", "DAY", "2027-01-01T00:00:00+08:00");
        doThrow(new CostLimitExceededException(new CostBudgetDecision(List.of(llmHit), false)))
                .when(budgetPort).prepareStream(ctx, 201L, "req-3");

        PlaygroundAutoStreamResult result = orchestrator.playgroundAutoChatStream(
                ctx, "auto",
                List.of(new ChatMessage("user", "你好")),
                Map.of(),
                "req-3", Instant.now());

        assertEquals(202L, result.decision().actualServiceId());
        assertEquals(2, result.decision().attemptIndex());
        verify(budgetPort, never()).abandon(any(), anyString());
    }

    private static RoutingPlan.PlannedCandidate candidate(Long serviceId, String name, String providerSettings) {
        return candidate(serviceId, name, providerSettings, 64000L);
    }

    private static RoutingPlan.PlannedCandidate candidate(Long serviceId, String name,
                                                          String providerSettings, Long contextWindow) {
        LlmServiceDO svc = new LlmServiceDO();
        svc.setServiceId(serviceId);
        svc.setName(name);
        svc.setProvider("openai");
        svc.setModelName(name);
        svc.setProviderSettings(providerSettings);
        svc.setContextWindow(contextWindow);
        RouteCandidateDescriptor desc = new RouteCandidateDescriptor(
                serviceId, name, "openai", name, providerSettings, contextWindow, 4096L,
                null, null, Map.of(ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT),
                Set.of(), true, null, null, null, null, 0);
        MultiObjectiveRouteScorer.ScoredCandidate scored = new MultiObjectiveRouteScorer.ScoredCandidate(
                desc, new ModelCapabilityProfile(2, 85, 80, 85, 90, 0, "CATALOG"),
                85.0D, 0.1D, false, 0.85D, 0.9D, 0.9D, 1.0D, 0.0D, 0.90D, false, false);
        return new RoutingPlan.PlannedCandidate(svc, UpstreamProtocol.OPENAI_COMPAT, scored);
    }

    private static RoutingPlan plan(int maxAttempts, List<RoutingPlan.PlannedCandidate> candidates) {
        RoutePolicyConfig policy = new RoutePolicyConfig(
                true, RouteStrategy.BALANCED, null, true, 1800, maxAttempts,
                UnpricedModelPolicy.MEDIAN_FALLBACK, false, 1L, true);
        RequestProfile reqProfile = new RequestProfile(
                ModelOperation.CHAT_COMPLETIONS, true, Set.of("model", "messages", "stream"),
                Set.of("role", "content"), Set.of("user"), RequestProfile.ToolChoiceKind.ABSENT,
                false, false, false, false, false, false, false, Set.of(),
                10L, null, 1, 0, 0, 0, 0, false, RequestProfile.ChatProtocolFacts.EMPTY);
        ComplexityAssessment assessment = new ComplexityAssessment(
                ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.9D, false,
                com.yonagi.verse.modules.llm.domain.routing.ClassificationSource.SEMANTIC_HYBRID,
                7L,
                new ComplexityAssessment.SemanticDiagnostic(
                        false, ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL,
                        ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, true,
                        0.83D, 0.88D, 0.65D, "l1-gen-greet-01", "日常寒暄", false));
        return new RoutingPlan(
                "auto", RouteStrategy.BALANCED, RouteStrategy.BALANCED.defaultWeights(),
                assessment, reqProfile, policy, candidates, List.of(), 2L, null, false);
    }
}
