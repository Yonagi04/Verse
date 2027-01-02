package com.yonagi.verse.modules.llm.service.routing;

import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO;
import com.yonagi.verse.modules.llm.api.BudgetInvocationMode;
import com.yonagi.verse.modules.llm.api.CostBudgetDecision;
import com.yonagi.verse.modules.llm.api.CostLimitExceededException;
import com.yonagi.verse.modules.llm.api.ForwardResult;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.RouteRateLimitException;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.api.RouteResponseHeaders;
import com.yonagi.verse.modules.llm.api.StreamForwardResult;
import com.yonagi.verse.modules.llm.api.UpstreamAttemptControl;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.FallbackExecutor;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.CooldownReason;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfile;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestFeatureExtractor;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.SessionIdentity;
import com.yonagi.verse.modules.llm.domain.routing.StickyAnchorState;
import com.yonagi.verse.modules.llm.domain.routing.StickyMigrationReason;
import com.yonagi.verse.modules.llm.domain.routing.TaskDomain;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.config.LlmUpstreamProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmPricingPeakPeriodDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServicePricingDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmPricingPeakPeriodMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServicePricingMapper;
import com.yonagi.verse.modules.llm.infra.provider.AdapterExchange;
import com.yonagi.verse.modules.llm.infra.provider.ProviderAdapter;
import com.yonagi.verse.modules.llm.infra.resilience.Resilience4jTimeLimiter;
import com.yonagi.verse.modules.llm.infra.routing.ModelRuntimeMetricsTracker;
import com.yonagi.verse.modules.llm.service.ForwardContext;
import com.yonagi.verse.modules.llm.service.InFlightRequestCoalescer;
import com.yonagi.verse.modules.llm.service.LlmBlockingExecutionPipeline;
import com.yonagi.verse.modules.llm.service.LlmForwardGuard;
import com.yonagi.verse.modules.llm.service.LlmMediaForwardOrchestrator;
import com.yonagi.verse.modules.llm.service.LlmStreamForwardOrchestrator;
import com.yonagi.verse.modules.llm.service.LlmUsageAuditPublisher;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.llm.service.TenantPricingRulesCacheReader;
import com.yonagi.verse.modules.llm.service.UpstreamFailureException;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricePeriodType;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.UsageNormalizerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmAutoRoutingExecutionTest {

    private ModelResolver modelResolver;
    private ProviderAdapter providerAdapter;
    private RateLimiter rateLimiter;
    private CircuitBreaker circuitBreaker;
    private Resilience4jTimeLimiter timeLimiter;
    private InvocationBudgetPort budgets;
    private LlmUsageAuditPublisher publisher;
    private LlmForwardGuard guard;
    private ModelRuntimeMetricsTracker metricsTracker;
    private LlmBlockingExecutionPipeline pipeline;
    private TenantAccessPort tenantAccess;

    @BeforeEach
    void setUp() {
        modelResolver = mock(ModelResolver.class);
        providerAdapter = mock(ProviderAdapter.class);
        rateLimiter = mock(RateLimiter.class);
        circuitBreaker = mock(CircuitBreaker.class);
        timeLimiter = mock(Resilience4jTimeLimiter.class);
        budgets = mock(InvocationBudgetPort.class);
        publisher = mock(LlmUsageAuditPublisher.class);
        tenantAccess = mock(TenantAccessPort.class);
        AesUtil aesUtil = mock(AesUtil.class);
        when(aesUtil.decrypt(any())).thenReturn("sk-test");
        guard = new LlmForwardGuard(tenantAccess, aesUtil, rateLimiter);
        metricsTracker = new ModelRuntimeMetricsTracker(new LlmRoutingProperties(), null);
        LlmUpstreamProperties upstreamProps = new LlmUpstreamProperties();
        upstreamProps.setMaxRetries(1);
        pipeline = new LlmBlockingExecutionPipeline(
                modelResolver, providerAdapter, rateLimiter, circuitBreaker,
                mock(FallbackExecutor.class), timeLimiter,
                new UsageNormalizerRegistry(List.of()), budgets, upstreamProps, guard, publisher);
        pipeline.setMetricsTracker(metricsTracker);
        when(timeLimiter.execute(any(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Callable<String> callable = inv.getArgument(1);
            return callable.call();
        });
    }

    @Test
    void syncAutoFailoverHandlesLlmBudgetAtBeginAndPermitWithNotSentCompleteAndFreshOutputBody() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();

        LlmServiceDO m1 = service(101L, "m1-cb", 200L);
        LlmServiceDO m2 = service(102L, "m2-begin-llm-budget", 256L);
        LlmServiceDO m3 = service(103L, "m3-permit-llm-budget", 512L);
        LlmServiceDO m4 = service(104L, "m4-ok", 1024L);
        RoutingPlan plan = buildPlan(List.of(m1, m2, m3, m4), 5);

        when(circuitBreaker.isOpen("101")).thenReturn(true);
        when(circuitBreaker.isOpen("102")).thenReturn(false);
        when(circuitBreaker.isOpen("103")).thenReturn(false);
        when(circuitBreaker.isOpen("104")).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);

        // m2 在 begin 命中单模型 LLM 预算 -> 安全切到 m3；m3 begin 成功，permit 命中 LLM 预算 -> 必须 complete(NOT_SENT) 后切 m4
        doThrow(budgetException("LLM"))
                .when(budgets).begin(ctx, 102L, "req-sync-1", Instant.EPOCH);
        UpstreamAttemptControl ctrlM3 = mock(UpstreamAttemptControl.class);
        UpstreamAttemptControl ctrlM4 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-sync-1")).thenReturn(ctrlM3, ctrlM4);
        doThrow(budgetException("LLM")).when(budgets).permit(ctx, 103L, "req-sync-1", ctrlM3);
        when(providerAdapter.forward(any())).thenReturn("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}");

        LlmBlockingExecutionPipeline.AutoBlockingExecutionResult result = pipeline.executeAutoCandidates(
                ctx, tenant, plan,
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS, "req-sync-1", Instant.EPOCH);

        // 1. 租户/Key 限流只校验一次
        verify(rateLimiter, times(1)).checkTenantAndKey(any());
        // 2. m3 permit 命中 LLM 预算前调用了 control.complete(NOT_SENT)，随后 m4 成功执行
        verify(ctrlM3).complete(UpstreamExecutionOutcome.NOT_SENT);
        verify(ctrlM4).complete(UpstreamExecutionOutcome.COMPLETED);
        assertSame(m4, result.actualService());
        assertEquals(4, result.attemptIndex());
        assertEquals("m4-ok", result.routeHeaders().routedModel());
        assertEquals(4, result.routeHeaders().attempts());

        // 3. m4 的请求体基于原始体计算（max_tokens=1024，未被 m3 的 512 污染）
        ArgumentCaptor<ForwardContext> ctxCaptor = ArgumentCaptor.forClass(ForwardContext.class);
        verify(providerAdapter).forward(ctxCaptor.capture());
        assertEquals(1024, JSON.parseObject(ctxCaptor.getValue().getBody()).getIntValue("max_tokens"));
    }

    @Test
    void syncAutoDoesNotFailoverOnUnknownOutcomeAndAttributesTenantBudgetFailureToLastUpstream() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        LlmServiceDO m1 = service(101L, "m1-unknown", 1024L);
        LlmServiceDO m2 = service(102L, "m2-never", 1024L);

        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);
        UpstreamAttemptControl ctrl1 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-unk")).thenReturn(ctrl1);
        when(budgets.blocksAmbiguousRetry(UpstreamExecutionOutcome.UNKNOWN)).thenReturn(true);
        when(providerAdapter.forward(any())).thenThrow(new UpstreamFailureException(
                "read timeout", LlmForwardErrorCodeEnum.UPSTREAM_TIMEOUT, true, UpstreamExecutionOutcome.UNKNOWN, true, 504, null));

        // 1. UNKNOWN 结果严禁切到 m2（防止双扣费），直接抛错
        assertThrows(UpstreamFailureException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, buildPlan(List.of(m1, m2), 3),
                "{\"model\":\"auto\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS, "req-unk", Instant.EPOCH));
        verify(providerAdapter, times(1)).forward(any());
        verify(publisher).publishFailureUsage(eq(ctx), eq(tenant), eq(m1), eq("req-unk"), anyLong(),
                eq(ModelOperation.CHAT_COMPLETIONS), any(), any());

        // 2. m1 上游可安全重试失败(NOT_SENT)后，m2 触发 TENANT 预算超限 -> 必须归因到 lastUpstreamService(m1) 而非 m2
        UpstreamAttemptControl ctrlA = mock(UpstreamAttemptControl.class);
        UpstreamAttemptControl ctrlB = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-tenant-budget")).thenReturn(ctrlA, ctrlB);
        when(budgets.hasUpstream("req-tenant-budget")).thenReturn(true);
        doThrow(new UpstreamFailureException(
                "connect refused", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true, UpstreamExecutionOutcome.NOT_SENT, true, 503, null))
                .when(providerAdapter).forward(any());
        doThrow(budgetException("TENANT")).when(budgets).permit(ctx, 102L, "req-tenant-budget", ctrlB);

        assertThrows(CostLimitExceededException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, buildPlan(List.of(m1, m2), 3),
                "{\"model\":\"auto\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS, "req-tenant-budget", Instant.EPOCH));
        verify(publisher).settleRejectedAttempt(eq(ctx), eq(tenant), eq(m1), eq("req-tenant-budget"),
                anyLong(), eq(ModelOperation.CHAT_COMPLETIONS), eq(UpstreamExecutionOutcome.NOT_SENT), any());
    }

    @Test
    void streamAutoFailoverInPrologueDoesNotAbandonOnLlmOnlyBudgetAndCancelDoesNotPenalizeTelemetry() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(tenant);

        LlmServiceDO m1 = service(201L, "stream-m1", 512L);
        LlmServiceDO m2 = service(202L, "stream-m2", 1024L);
        SmartModelRouter mockRouter = mock(SmartModelRouter.class);
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.CHAT_COMPLETIONS), anyString(),
                eq("auto"), eq(RouteRequestOptions.EMPTY), any(), eq(false)))
                .thenReturn(buildPlan(List.of(m1, m2), 3));

        LlmStreamForwardOrchestrator streamOrch = new LlmStreamForwardOrchestrator(
                modelResolver, providerAdapter, mock(LlmServiceMapper.class),
                rateLimiter, circuitBreaker, new UsageNormalizerRegistry(List.of()),
                budgets, new LlmUpstreamProperties(), guard, publisher);
        streamOrch.setSmartModelRouter(mockRouter);
        streamOrch.setMetricsTracker(metricsTracker);

        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);
        // m1 在 prepareStream 命中单模型 LLM 预算 -> 严禁调用 abandon()，直接对 m2 调用 prepareStream
        doThrow(budgetException("LLM")).when(budgets).prepareStream(ctx, 201L, "req-stream-1");
        when(providerAdapter.stream(any())).thenReturn(Flux.just(
                ServerSentEvent.builder("{\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}").build(),
                ServerSentEvent.builder("[DONE]").build()));

        StreamForwardResult res = streamOrch.chatCompletionStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"messages\":[]}",
                RouteRequestOptions.EMPTY, "req-stream-1", Instant.now());

        verify(budgets, never()).abandon(any(), eq("req-stream-1"));
        verify(budgets, times(1)).begin(eq(ctx), eq(201L), eq("req-stream-1"), any(), eq(BudgetInvocationMode.STREAM));
        verify(budgets).prepareStream(ctx, 202L, "req-stream-1");
        assertEquals("stream-m2", res.routeHeaders().routedModel());
        assertEquals(2, res.routeHeaders().attempts());

        // 客户端取消流不污染遥测错误率
        res.stream().take(1).blockLast();
        assertEquals(1.0D, metricsTracker.snapshot(202L).successRate());
    }

    @Test
    void streamAutoAbandonsOrNeverBeginsWhenForwardContextBuildFails() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(tenant);

        AesUtil failingAes = mock(AesUtil.class);
        when(failingAes.decrypt("bad-cipher")).thenThrow(new IllegalStateException("corrupted key"));
        when(failingAes.decrypt("ok-cipher")).thenReturn("sk-ok");
        LlmForwardGuard customGuard = new LlmForwardGuard(tenantAccess, failingAes, rateLimiter);

        LlmServiceDO badM1 = service(211L, "stream-bad-m1", 512L);
        badM1.setApiKey("bad-cipher");
        LlmServiceDO okM1 = service(212L, "stream-ok-m1", 512L);
        okM1.setApiKey("ok-cipher");
        LlmServiceDO badM2 = service(213L, "stream-bad-m2", 512L);
        badM2.setApiKey("bad-cipher");

        SmartModelRouter mockRouter = mock(SmartModelRouter.class);
        LlmStreamForwardOrchestrator streamOrch = new LlmStreamForwardOrchestrator(
                modelResolver, providerAdapter, mock(LlmServiceMapper.class),
                rateLimiter, circuitBreaker, new UsageNormalizerRegistry(List.of()),
                budgets, new LlmUpstreamProperties(), customGuard, publisher);
        streamOrch.setSmartModelRouter(mockRouter);

        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);

        // 1. 候选 1 密钥解密失败 -> 在 begin 之前失败，零预算占位泄露
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.CHAT_COMPLETIONS), anyString(),
                eq("auto"), eq(RouteRequestOptions.EMPTY), any(), eq(false)))
                .thenReturn(buildPlan(List.of(badM1), 2));
        assertThrows(IllegalStateException.class, () -> streamOrch.chatCompletionStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                RouteRequestOptions.EMPTY, "req-stream-bad1", Instant.now()));
        verify(budgets, never()).begin(any(), anyLong(), eq("req-stream-bad1"), any(), any());

        // 2. 候选 1 begin 成功且 prepareStream 命中单模型 LLM 预算 -> 切候选 2 后密钥解密失败，必须执行 noteFailure + abandon
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.CHAT_COMPLETIONS), anyString(),
                eq("auto"), eq(RouteRequestOptions.EMPTY), any(), eq(false)))
                .thenReturn(buildPlan(List.of(okM1, badM2), 2));
        doThrow(budgetException("LLM")).when(budgets).prepareStream(ctx, 212L, "req-stream-bad2");
        assertThrows(IllegalStateException.class, () -> streamOrch.chatCompletionStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                RouteRequestOptions.EMPTY, "req-stream-bad2", Instant.now()));
        verify(budgets).noteFailure(eq("req-stream-bad2"), anyString(), anyString());
        verify(budgets).abandon(ctx, "req-stream-bad2");
    }

    @Test
    void syncAutoSettlesOrAbandonsWhenFailoverCandidatePreparationThrowsOutsideInnerTry() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();

        AesUtil failingAes = mock(AesUtil.class);
        when(failingAes.decrypt("ok-cipher")).thenReturn("sk-ok");
        when(failingAes.decrypt("bad-cipher")).thenThrow(new IllegalStateException("corrupted key"));
        LlmForwardGuard customGuard = new LlmForwardGuard(tenantAccess, failingAes, rateLimiter);
        LlmBlockingExecutionPipeline customPipeline = new LlmBlockingExecutionPipeline(
                modelResolver, providerAdapter, rateLimiter, circuitBreaker,
                mock(FallbackExecutor.class), timeLimiter,
                new UsageNormalizerRegistry(List.of()), budgets, new LlmUpstreamProperties(), customGuard, publisher);

        LlmServiceDO m1 = service(301L, "sync-m1", 512L);
        m1.setApiKey("ok-cipher");
        LlmServiceDO m2Bad = service(302L, "sync-m2-bad", 512L);
        m2Bad.setApiKey("bad-cipher");

        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);

        // 1. 候选 1 已有上游可重试失败(hasUpstream=true) -> 切候选 2 密文解密失败时，必须归因 m1 执行 settleRejectedAttempt
        UpstreamAttemptControl ctrl1 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-sync-esc-up")).thenReturn(ctrl1);
        when(budgets.hasUpstream("req-sync-esc-up")).thenReturn(true);
        doThrow(new UpstreamFailureException("conn refused", LlmForwardErrorCodeEnum.UPSTREAM_ERROR,
                true, UpstreamExecutionOutcome.NOT_SENT, true, 503, null))
                .when(providerAdapter).forward(any());
        assertThrows(IllegalStateException.class, () -> customPipeline.executeAutoCandidates(
                ctx, tenant, buildPlan(List.of(m1, m2Bad), 2),
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS, "req-sync-esc-up", Instant.EPOCH));
        verify(budgets).noteFailure(eq("req-sync-esc-up"), eq("UPSTREAM"), anyString());
        verify(publisher).settleRejectedAttempt(eq(ctx), eq(tenant), eq(m1), eq("req-sync-esc-up"),
                anyLong(), eq(ModelOperation.CHAT_COMPLETIONS), eq(UpstreamExecutionOutcome.NOT_SENT), any());

        // 2. 候选 1 仅 begin 成功、permit 命中单模型 LLM 预算(hasUpstream=false) -> 切候选 2 密文解密失败，必须 abandon
        UpstreamAttemptControl ctrl2 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-sync-esc-no-up")).thenReturn(ctrl2);
        when(budgets.hasUpstream("req-sync-esc-no-up")).thenReturn(false);
        doThrow(budgetException("LLM")).when(budgets).permit(ctx, 301L, "req-sync-esc-no-up", ctrl2);
        assertThrows(IllegalStateException.class, () -> customPipeline.executeAutoCandidates(
                ctx, tenant, buildPlan(List.of(m1, m2Bad), 2),
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS, "req-sync-esc-no-up", Instant.EPOCH));
        verify(budgets).abandon(ctx, "req-sync-esc-no-up");
    }

    @Test
    void streamRecordsTimeoutInTelemetryFinalizesBeforeSideEffectsAndPassesTenantForResponses() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(tenant);

        LlmServiceDO m1 = service(401L, "stream-timeout-m", 512L);
        SmartModelRouter mockRouter = mock(SmartModelRouter.class);
        ModelRuntimeMetricsTracker failingTracker = mock(ModelRuntimeMetricsTracker.class);
        doThrow(new RuntimeException("telemetry boom")).when(failingTracker).recordSuccess(anyLong(), anyLong(), anyLong());
        doThrow(new RuntimeException("sticky boom")).when(mockRouter)
                .onAutoExecutionSuccess(any(), any(), any(), any(), any(), anyLong(), anyLong(), any(), any());

        LlmUpstreamProperties shortTimeoutProps = new LlmUpstreamProperties();
        shortTimeoutProps.setStreamIdleTimeoutMs(50L);

        LlmStreamForwardOrchestrator realTrackerOrch = new LlmStreamForwardOrchestrator(
                modelResolver, providerAdapter, mock(LlmServiceMapper.class),
                rateLimiter, circuitBreaker, new UsageNormalizerRegistry(List.of()),
                budgets, shortTimeoutProps, guard, publisher);
        realTrackerOrch.setSmartModelRouter(mockRouter);
        realTrackerOrch.setMetricsTracker(metricsTracker);

        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.CHAT_COMPLETIONS), anyString(),
                eq("auto"), eq(RouteRequestOptions.EMPTY), any(), eq(false)))
                .thenReturn(buildPlan(List.of(m1), 2));

        // 1. 连续 3 次流式空闲超时（Reactor TimeoutException）必须计入遥测失败并触发冷却
        when(providerAdapter.stream(any())).thenReturn(Flux.never());
        for (int i = 0; i < 3; i++) {
            StreamForwardResult res = realTrackerOrch.chatCompletionStreamWithHeaders(
                    ctx, "{\"model\":\"auto\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    RouteRequestOptions.EMPTY, "req-stream-to-" + i, Instant.now());
            assertThrows(RuntimeException.class, () -> res.stream().collectList().block());
        }
        assertTrue(metricsTracker.snapshot(401L).successRate() < 0.5D);
        assertTrue(metricsTracker.snapshot(401L).cooldownRemainingMs() > 0L);

        // 2. doOnComplete 即使遥测和粘性旁路抛异常，终态结算 publishTokenUsage 仍必须执行
        LlmStreamForwardOrchestrator sideEffectFailOrch = new LlmStreamForwardOrchestrator(
                modelResolver, providerAdapter, mock(LlmServiceMapper.class),
                rateLimiter, circuitBreaker, new UsageNormalizerRegistry(List.of()),
                budgets, new LlmUpstreamProperties(), guard, publisher);
        sideEffectFailOrch.setSmartModelRouter(mockRouter);
        sideEffectFailOrch.setMetricsTracker(failingTracker);
        when(providerAdapter.stream(any())).thenReturn(Flux.just(
                ServerSentEvent.builder("{\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}").build(),
                ServerSentEvent.builder("[DONE]").build()));
        StreamForwardResult completeRes = sideEffectFailOrch.chatCompletionStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                RouteRequestOptions.EMPTY, "req-stream-side-fail", Instant.now());
        completeRes.stream().collectList().block();
        verify(publisher).publishTokenUsage(eq(ctx), eq(10L), eq(m1), any(), eq("req-stream-side-fail"),
                eq("SUCCESS"), anyString(), anyLong(), eq(ModelOperation.CHAT_COMPLETIONS), any(), any(), any(), any());

        // 3. streamAutoCore 转发 RESPONSES 必须传入 tenant 保留媒体上限配额
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.RESPONSES), anyString(),
                eq("auto"), eq(RouteRequestOptions.EMPTY), any(), eq(false)))
                .thenReturn(buildPlan(List.of(m1), 2));
        ArgumentCaptor<ForwardContext> respCtxCaptor = ArgumentCaptor.forClass(ForwardContext.class);
        when(providerAdapter.stream(respCtxCaptor.capture())).thenReturn(Flux.empty());
        StreamForwardResult respRes = realTrackerOrch.responsesStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"input\":\"hi\"}",
                RouteRequestOptions.EMPTY, "req-resp-tenant", Instant.now());
        respRes.stream().collectList().block();
        assertNotNull(respCtxCaptor.getValue().getMaxUploadBytes());
    }

    @Test
    void mediaOrchestratorRejectsAutoAliasWithA000807() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(standardTenant());
        LlmMediaForwardOrchestrator media = new LlmMediaForwardOrchestrator(
                modelResolver, providerAdapter, rateLimiter, circuitBreaker,
                new UsageNormalizerRegistry(List.of()), budgets, guard, publisher);
        ClientException ex = assertThrows(ClientException.class, () -> media.media(
                ctx, ModelOperation.SPEECH, "auto",
                new AdapterExchange.BinaryRequest(ModelOperation.SPEECH, null, new byte[0]), "req-media", Instant.now()));
        assertEquals(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED.code(), ex.getErrorCode());
    }

    @Test
    void coalescerPropagatesRouteHeadersAndSeparatesDifferentStrategyFingerprints() throws Exception {
        InFlightRequestCoalescer coalescer = new InFlightRequestCoalescer();
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();

        var pool = Executors.newFixedThreadPool(3);
        try {
            RouteResponseHeaders h1 = new RouteResponseHeaders("auto", "m-fast", "COST_FIRST", "L1_SIMPLE", 2L, 1);
            Future<InFlightRequestCoalescer.CoalescedResult<ForwardResult>> f1 = pool.submit(() ->
                    coalescer.executeTyped(ctx, ModelOperation.CHAT_COMPLETIONS, "application/json",
                            "COST_FIRST|s1", "{\"model\":\"auto\"}", "req-1", () -> {
                                executions.incrementAndGet();
                                entered.countDown();
                                try {
                                    release.await();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new RuntimeException(e);
                                }
                                return new ForwardResult("{\"id\":\"1\"}", h1);
                            }));
            entered.await();

            // 同指纹并发调用合并，拿到完全一致的 RouteResponseHeaders
            Future<InFlightRequestCoalescer.CoalescedResult<ForwardResult>> f2 = pool.submit(() ->
                    coalescer.executeTyped(ctx, ModelOperation.CHAT_COMPLETIONS, "application/json",
                            "COST_FIRST|s1", "{\"model\":\"auto\"}", "req-2", () -> {
                                executions.incrementAndGet();
                                return new ForwardResult("{\"id\":\"should-not-run\"}", null);
                            }));

            // 不同策略指纹不合并，独立执行
            RouteResponseHeaders h3 = new RouteResponseHeaders("auto", "m-strong", "QUALITY_FIRST", "L1_SIMPLE", 3L, 1);
            Future<InFlightRequestCoalescer.CoalescedResult<ForwardResult>> f3 = pool.submit(() ->
                    coalescer.executeTyped(ctx, ModelOperation.CHAT_COMPLETIONS, "application/json",
                            "QUALITY_FIRST|s1", "{\"model\":\"auto\"}", "req-3", () -> {
                                executions.incrementAndGet();
                                return new ForwardResult("{\"id\":\"3\"}", h3);
                            }));

            // 确认 f3 立即完成而不被 f1 阻塞
            var r3 = f3.get();
            assertEquals("m-strong", r3.payload().routeHeaders().routedModel());

            release.countDown();
            var r1 = f1.get();
            var r2 = f2.get();
            assertEquals("req-1", r2.requestId());
            assertEquals("m-fast", r2.payload().routeHeaders().routedModel());
            assertEquals(r1.payload(), r2.payload());
            assertNotEquals(r1.requestId(), r3.requestId());
            assertEquals(2, executions.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void runtimeMetricsTrackerAppliesCooldownFor429And401AndIgnoresClient400() {
        ModelRuntimeMetricsTracker tracker = new ModelRuntimeMetricsTracker(new LlmRoutingProperties(), null);

        // 客户端 400 不应影响健康度或触发冷却
        tracker.recordFailure(1L, new UpstreamFailureException(
                "bad request", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, false, UpstreamExecutionOutcome.REJECTED, false, 400, null));
        assertEquals(0L, tracker.snapshot(1L).cooldownRemainingMs());
        assertEquals(1.0D, tracker.snapshot(1L).successRate());

        // 429 触发冷却
        tracker.recordFailure(2L, new UpstreamFailureException(
                "rate limited", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true, UpstreamExecutionOutcome.REJECTED, true, 429, null));
        assertTrue(tracker.snapshot(2L).cooldownRemainingMs() > 0L);

        // 401 触发长冷却（默认 60s，高于 429 的 20s 冷却）
        tracker.recordFailure(3L, new UpstreamFailureException(
                "unauthorized", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, false, UpstreamExecutionOutcome.REJECTED, false, 401, null));
        assertTrue(tracker.snapshot(3L).cooldownRemainingMs() > tracker.snapshot(2L).cooldownRemainingMs());

        // 成功样本更新 EWMA
        tracker.recordSuccess(4L, 120L, 480L);
        tracker.recordSuccess(4L, 220L, 580L);
        assertEquals(2L, tracker.snapshot(4L).samples());
        assertTrue(tracker.snapshot(4L).ewmaTtftMs() > 120D);
        assertTrue(tracker.snapshot(4L).ewmaE2eMs() > 480D);

        // 连续 3 次 5xx 触发服务级短暂冷却
        UpstreamFailureException err500 = new UpstreamFailureException(
                "internal error", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true, UpstreamExecutionOutcome.REJECTED, true, 500, null);
        tracker.recordFailure(5L, err500);
        tracker.recordFailure(5L, err500);
        assertEquals(0L, tracker.snapshot(5L).cooldownRemainingMs());
        tracker.recordFailure(5L, err500);
        assertTrue(tracker.snapshot(5L).cooldownRemainingMs() > 0L);

        // Redis Lua 原子合并刷新 + Pipeline 批量拉取 + 远端纯失败/冷却不被忽略 + 本地缓存有界
        org.springframework.data.redis.core.StringRedisTemplate redis =
                mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        long now = System.currentTimeMillis();
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of("100", "400", "1", "0", "1.0", "0", "0", String.valueOf(now)));
        when(redis.executePipelined(any(org.springframework.data.redis.core.SessionCallback.class)))
                .thenReturn(List.of(
                        Map.of("ttft", "300", "e2e", "900", "succ", "20", "fail", "0", "samples", "20",
                                "sr", "1.0", "cdUntil", "0", "lastCdEnd", "0", "updatedAt", String.valueOf(now)),
                        Map.of("ttft", "0", "e2e", "0", "succ", "0", "fail", "10", "samples", "0",
                                "sr", "0.0", "cdUntil", String.valueOf(now + 15_000L),
                                "lastCdEnd", String.valueOf(now + 15_000L), "updatedAt", String.valueOf(now))
                ));
        ModelRuntimeMetricsTracker clusterTracker = new ModelRuntimeMetricsTracker(new LlmRoutingProperties(), redis);
        clusterTracker.recordSuccess(6L, 100L, 400L);
        clusterTracker.flushDirtyMetricsToRedis();
        verify(redis, times(1)).execute(any(org.springframework.data.redis.core.script.RedisScript.class), anyList(), any(Object[].class));

        // 单次 snapshotBatch 触发 1 次 Pipeline，且同时正确吸收纯失败远端实例的 0% 成功率与冷却时间
        clusterTracker.recordSuccess(8L, 100L, 300L); // 本地有 1 次成功，但远端有 10 次失败 + 15s 冷却
        Map<Long, ModelRuntimeMetricsTracker.TelemetryView> batch = clusterTracker.snapshotBatch(List.of(7L, 8L));
        verify(redis, times(1)).executePipelined(any(org.springframework.data.redis.core.SessionCallback.class));
        assertEquals(20L, batch.get(7L).samples());
        assertEquals(300D, batch.get(7L).ewmaTtftMs());
        assertTrue(batch.get(8L).cooldownRemainingMs() > 0L, "远端冷却状态必须合并生效");
        assertTrue(batch.get(8L).successRate() < 0.2D, "远端纯失败实例必须拉低聚合成功率而非被忽略");
        // 2s 内二次批量读取命中本地远端缓存，零额外 Redis 往返
        clusterTracker.snapshotBatch(List.of(7L, 8L));
        verify(redis, times(1)).executePipelined(any(org.springframework.data.redis.core.SessionCallback.class));

        // 验证本地状态缓存严格有界（不超过配置的 maxTrackedServices）
        LlmRoutingProperties boundedProps = new LlmRoutingProperties();
        boundedProps.getTelemetry().setMaxTrackedServices(100);
        ModelRuntimeMetricsTracker boundedTracker = new ModelRuntimeMetricsTracker(boundedProps, null);
        for (long sid = 1L; sid <= 200L; sid++) {
            boundedTracker.recordSuccess(sid, 10L, 50L);
        }
        boundedTracker.flushDirtyMetricsToRedis();
        assertTrue(boundedTracker.localTrackedCount() <= 100L);

        // 验证 Redis 远端拉取失败后启用短期进程级退避：退避窗口内连续多次 snapshotBatch 仅触发 1 次 Pipeline 并降级读本地指标
        org.springframework.data.redis.core.StringRedisTemplate brokenRedis =
                mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        when(brokenRedis.executePipelined(any(org.springframework.data.redis.core.SessionCallback.class)))
                .thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("redis down"));
        ModelRuntimeMetricsTracker backoffTracker = new ModelRuntimeMetricsTracker(new LlmRoutingProperties(), brokenRedis);
        backoffTracker.recordSuccess(99L, 80L, 240L);
        Map<Long, ModelRuntimeMetricsTracker.TelemetryView> firstRead = backoffTracker.snapshotBatch(List.of(99L));
        Map<Long, ModelRuntimeMetricsTracker.TelemetryView> secondRead = backoffTracker.snapshotBatch(List.of(99L, 100L));
        verify(brokenRedis, times(1)).executePipelined(any(org.springframework.data.redis.core.SessionCallback.class));
        assertEquals(1L, firstRead.get(99L).samples());
        assertEquals(80D, secondRead.get(99L).ewmaTtftMs());
    }

    @Test
    void pricingResolverBatchResolvesPeakBaseAndUnpricedInSingleTenantPass() {
        LlmServicePricingMapper priceMapper = mock(LlmServicePricingMapper.class);
        LlmPricingPeakPeriodMapper peakMapper = mock(LlmPricingPeakPeriodMapper.class);
        TenantPricingRulesCacheReader batchReader = new TenantPricingRulesCacheReader(priceMapper, peakMapper);
        PricingResolver resolver = new PricingResolver(priceMapper, peakMapper, mock(com.yonagi.verse.common.cache.QueryCache.class));
        resolver.setTenantRulesCacheReader(batchReader);

        LlmServicePricingDO p1 = new LlmServicePricingDO();
        p1.setPricingId(11L);
        p1.setServiceId(101L);
        p1.setBillingMode(BillingMode.TOKEN.name());
        p1.setCurrency("CNY");
        p1.setEffectiveFrom(LocalDateTime.parse("2026-11-01T00:00:00"));
        p1.setBaseCacheMissInputPriceFen(new BigDecimal("20"));
        p1.setBaseOutputPriceFen(new BigDecimal("40"));

        LlmServicePricingDO futureP2 = new LlmServicePricingDO();
        futureP2.setPricingId(12L);
        futureP2.setServiceId(102L);
        futureP2.setBillingMode(BillingMode.TOKEN.name());
        futureP2.setCurrency("CNY");
        futureP2.setEffectiveFrom(LocalDateTime.parse("2026-12-01T00:00:00"));
        futureP2.setBaseCacheMissInputPriceFen(new BigDecimal("50"));
        futureP2.setBaseOutputPriceFen(new BigDecimal("100"));

        LlmPricingPeakPeriodDO mondayPeak = new LlmPricingPeakPeriodDO();
        mondayPeak.setPricingId(11L);
        mondayPeak.setPeriodId(5L);
        mondayPeak.setWeekdayMask(1); // Monday
        mondayPeak.setStartMinute(9 * 60);
        mondayPeak.setEndMinute(10 * 60);
        mondayPeak.setPeakCacheMissInputPriceFen(new BigDecimal("80"));
        mondayPeak.setPeakOutputPriceFen(new BigDecimal("160"));

        when(priceMapper.selectList(any())).thenReturn(List.of(p1, futureP2));
        when(peakMapper.selectList(any())).thenReturn(List.of(mondayPeak));

        // 2026-11-02 09:30 Asia/Shanghai = 2026-11-02T01:30:00Z (Monday Peak)
        Map<Long, PricingSnapshot> resolved = resolver.resolveBatch(
                10L, List.of(101L, 102L, 103L), Instant.parse("2026-11-02T01:30:00Z"));

        assertEquals(PricePeriodType.PEAK, resolved.get(101L).periodType());
        assertEquals(new BigDecimal("80"), resolved.get(101L).cacheMissInputPriceFen());
        assertFalse(resolved.get(102L).priced(), "未到生效时间的未来版本应视为未定价");
        assertFalse(resolved.get(103L).priced(), "无定价行服务应返回 unpriced 快照");
        verify(priceMapper, times(1)).selectList(any());
        verify(peakMapper, times(1)).selectList(any());
    }

    @Test
    void jsonOrchestratorRejectsAutoForEmbeddingsAndRunsAutoPreflightAndCompletionOnce() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(tenant);

        SmartModelRouter mockRouter = mock(SmartModelRouter.class);
        LlmBlockingExecutionPipeline mockPipeline = mock(LlmBlockingExecutionPipeline.class);
        com.yonagi.verse.modules.llm.service.LlmJsonForwardOrchestrator jsonOrch =
                new com.yonagi.verse.modules.llm.service.LlmJsonForwardOrchestrator(
                        modelResolver, budgets, guard, mockPipeline, publisher);
        jsonOrch.setSmartModelRouter(mockRouter);

        // 1. Embeddings 使用 auto 直接被编排器拒绝 400 A000807（不查路由也不查模型解析器）
        ClientException embEx = assertThrows(ClientException.class, () -> jsonOrch.jsonCompletionWithHeaders(
                ctx, ModelOperation.EMBEDDINGS, "{\"model\":\"auto\",\"input\":\"hi\"}",
                RouteRequestOptions.EMPTY, "req-emb", Instant.now()));
        assertEquals(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED.code(), embEx.getErrorCode());

        // 2. Chat preflight 仅走无状态 preflightAutoRequest，不触发 plan()
        jsonOrch.preflight(ctx, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                RouteRequestOptions.of("COST_FIRST", "s1"));
        verify(mockRouter).preflightAutoRequest(eq(tenant), eq(ModelOperation.CHAT_COMPLETIONS),
                anyString(), eq("auto"), eq(RouteRequestOptions.of("COST_FIRST", "s1")));
        verify(mockRouter, never()).plan(any(), any(), any(), any(), any(), any(), any(), eq(false));

        // 3. Chat 正式执行单次路由并返回精确路由头，同时刷新会话粘性
        LlmServiceDO selected = service(101L, "fast-mini", 1024L);
        RoutingPlan plan = buildPlan(List.of(selected), 3);
        RouteResponseHeaders expectedHeaders = new RouteResponseHeaders("auto", "fast-mini", "BALANCED", "L1_SIMPLE", 2L, 1);
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.CHAT_COMPLETIONS), anyString(),
                eq("auto"), any(), any(), eq(false))).thenReturn(plan);
        when(mockPipeline.executeAutoCandidates(eq(ctx), eq(tenant), eq(plan), anyString(),
                eq(ModelOperation.CHAT_COMPLETIONS), eq("req-chat-auto"), any()))
                .thenReturn(new LlmBlockingExecutionPipeline.AutoBlockingExecutionResult(
                        selected, guard.buildRateContext(ctx, tenant, selected),
                        "{\"model\":\"gpt-4o-mini\",\"choices\":[]}", 1, expectedHeaders));
        when(publisher.settleAndPublishWithDetails(eq(ctx), eq(tenant), eq(selected), any(), anyString(),
                anyString(), eq("req-chat-auto"), anyLong(), eq(ModelOperation.CHAT_COMPLETIONS), eq(expectedHeaders)))
                .thenReturn(new LlmUsageAuditPublisher.SettlementResult(
                        "{\"model\":\"gpt-4o-mini\",\"choices\":[]}", null, null));

        ForwardResult res = jsonOrch.jsonCompletionWithHeaders(
                ctx, ModelOperation.CHAT_COMPLETIONS,
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                RouteRequestOptions.EMPTY, "req-chat-auto", Instant.now());
        assertEquals(expectedHeaders, res.routeHeaders());
        verify(mockRouter).onAutoExecutionSuccess(eq(ctx), eq(tenant), eq(plan), eq(selected),
                eq(ModelOperation.CHAT_COMPLETIONS), eq(0L), anyLong(), any(), any());
    }

    @Test
    void auditEventHandlerPersistsRoutingFieldsAndHandlesDuplicateRequestIdIdempotently() {
        com.yonagi.verse.modules.llm.infra.mapper.LlmAuditLogMapper auditMapper =
                mock(com.yonagi.verse.modules.llm.infra.mapper.LlmAuditLogMapper.class);
        software.amazon.awssdk.services.s3.S3Client s3 = mock(software.amazon.awssdk.services.s3.S3Client.class);
        com.yonagi.verse.modules.llm.service.LlmAuditEventHandler handler =
                new com.yonagi.verse.modules.llm.service.LlmAuditEventHandler(auditMapper, s3);

        com.yonagi.verse.modules.llm.service.LlmAuditEvent event = new com.yonagi.verse.modules.llm.service.LlmAuditEvent();
        event.setRequestId("req-audit-dup");
        event.setTenantId(10L);
        event.setUserId(1L);
        event.setApiKeyId(99L);
        event.setServiceId(101L);
        event.setModel("deepseek-chat");
        event.setStatus("SUCCESS");
        event.setRequestedModel("auto:cost");
        event.setRouteStrategy("COST_FIRST");
        event.setRouteComplexity("L1_SIMPLE");
        event.setRouteLatencyMs(4);

        handler.onEvent(event);
        ArgumentCaptor<com.yonagi.verse.modules.llm.infra.entity.LlmAuditLogDO> saved =
                ArgumentCaptor.forClass(com.yonagi.verse.modules.llm.infra.entity.LlmAuditLogDO.class);
        verify(auditMapper).insert(saved.capture());
        assertEquals("auto:cost", saved.getValue().getRequestedModel());
        assertEquals("COST_FIRST", saved.getValue().getRouteStrategy());
        assertEquals("L1_SIMPLE", saved.getValue().getRouteComplexity());
        assertEquals(4, saved.getValue().getRouteLatencyMs());

        // 重复投递触发 DuplicateKeyException 且表内已存在 requestId -> 幂等忽略不抛错
        doThrow(new org.springframework.dao.DuplicateKeyException("uk_request_id"))
                .when(auditMapper).insert(any());
        when(auditMapper.countByRequestId("req-audit-dup")).thenReturn(1L);
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> handler.onEvent(event));
    }

    @Test
    void syncAutoSuccessIsolatesTelemetryAndCircuitSideEffectExceptionsAfterFinalizing() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        LlmServiceDO m1 = service(301L, "m1-ok", 1024L);
        RoutingPlan plan = buildPlan(List.of(m1), 2);

        ModelRuntimeMetricsTracker failingTracker = mock(ModelRuntimeMetricsTracker.class);
        doThrow(new RuntimeException("telemetry down")).when(failingTracker).recordSuccess(eq(301L), anyLong(), anyLong());
        doThrow(new RuntimeException("cb down")).when(circuitBreaker).recordSuccess("301");
        pipeline.setMetricsTracker(failingTracker);

        when(circuitBreaker.isOpen("301")).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);
        UpstreamAttemptControl ctrl = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-side-ok")).thenReturn(ctrl);
        when(providerAdapter.forward(any())).thenReturn("{\"choices\":[{\"message\":{\"content\":\"done\"}}]}");

        LlmBlockingExecutionPipeline.AutoBlockingExecutionResult result = pipeline.executeAutoCandidates(
                ctx, tenant, plan,
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS, "req-side-ok", Instant.EPOCH);

        assertSame(m1, result.actualService());
        assertEquals("{\"choices\":[{\"message\":{\"content\":\"done\"}}]}", result.response());
        verify(budgets).finalizing("req-side-ok");
        verify(ctrl).complete(UpstreamExecutionOutcome.COMPLETED);
        verify(ctrl, never()).complete(UpstreamExecutionOutcome.UNKNOWN);
        verify(budgets, never()).noteFailure(eq("req-side-ok"), anyString(), anyString());
        verify(publisher, never()).settleRejectedAttempt(any(), any(), any(), eq("req-side-ok"), anyLong(), any(), any(), any());
    }

    @Test
    void syncAutoFailureIsolatesTelemetryAndCircuitExceptionsDuringFailoverAndTerminalFailure() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        LlmServiceDO m1 = service(302L, "m1-fail", 1024L);
        LlmServiceDO m2 = service(303L, "m2-ok", 1024L);

        ModelRuntimeMetricsTracker failingTracker = mock(ModelRuntimeMetricsTracker.class);
        doThrow(new RuntimeException("telemetry fail error")).when(failingTracker).recordFailure(anyLong(), any());
        doThrow(new RuntimeException("cb fail error")).when(circuitBreaker).recordFailure(anyString());
        pipeline.setMetricsTracker(failingTracker);

        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);

        // 1. m1 可安全重试失败且遥测/熔断记账抛异常 -> 仍应成功切换 m2 返回
        UpstreamAttemptControl ctrl1 = mock(UpstreamAttemptControl.class);
        UpstreamAttemptControl ctrl2 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-failover-safe")).thenReturn(ctrl1, ctrl2);
        when(providerAdapter.forward(any()))
                .thenThrow(new UpstreamFailureException(
                        "connect refused", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true,
                        UpstreamExecutionOutcome.NOT_SENT, true, 503, null))
                .thenReturn("{\"choices\":[{\"message\":{\"content\":\"recovered\"}}]}");

        LlmBlockingExecutionPipeline.AutoBlockingExecutionResult recovered = pipeline.executeAutoCandidates(
                ctx, tenant, buildPlan(List.of(m1, m2), 2),
                "{\"model\":\"auto\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS, "req-failover-safe", Instant.EPOCH);
        assertSame(m2, recovered.actualService());
        assertEquals(2, recovered.attemptIndex());

        // 2. 不可重试失败且遥测抛异常 -> 仍抛出原 UpstreamFailureException 并发布失败用量与审计
        UpstreamAttemptControl ctrl3 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-terminal-safe")).thenReturn(ctrl3);
        when(budgets.blocksAmbiguousRetry(UpstreamExecutionOutcome.UNKNOWN)).thenReturn(true);
        UpstreamFailureException original = new UpstreamFailureException(
                "read timeout", LlmForwardErrorCodeEnum.UPSTREAM_TIMEOUT, true,
                UpstreamExecutionOutcome.UNKNOWN, true, 504, null);
        when(providerAdapter.forward(any())).thenThrow(original);

        UpstreamFailureException thrown = assertThrows(UpstreamFailureException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, buildPlan(List.of(m1, m2), 2),
                "{\"model\":\"auto\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS, "req-terminal-safe", Instant.EPOCH));
        assertSame(original, thrown);
        verify(publisher).publishFailureUsage(eq(ctx), eq(tenant), eq(m1), eq("req-terminal-safe"), anyLong(),
                eq(ModelOperation.CHAT_COMPLETIONS), eq(original), any());
        verify(publisher).publishAudit(eq(ctx), eq(tenant), eq(m1), anyString(), eq(null),
                eq("req-terminal-safe"), anyLong(), eq("FAIL"), eq(original.getErrorCode()),
                eq(ModelOperation.CHAT_COMPLETIONS), any());
    }

    @Test
    void executeWithFallbackIsolatesTelemetrySuccessAndFailureSideEffects() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        LlmServiceDO primary = service(304L, "primary-m", 1024L);
        var primaryCtx = guard.buildRateContext(ctx, tenant, primary);

        ModelRuntimeMetricsTracker failingTracker = mock(ModelRuntimeMetricsTracker.class);
        doThrow(new RuntimeException("telemetry succ error")).when(failingTracker).recordSuccess(eq(304L), anyLong(), anyLong());
        doThrow(new RuntimeException("telemetry fail error")).when(failingTracker).recordFailure(eq(304L), any());
        pipeline.setMetricsTracker(failingTracker);

        when(modelResolver.protocolFor(primary, ModelOperation.CHAT_COMPLETIONS)).thenReturn(UpstreamProtocol.OPENAI_COMPAT);
        when(circuitBreaker.isOpen("304")).thenReturn(false);

        // 1. 首次调用直接成功，但遥测抛异常 -> 不应落入 executeWithFallback catch 覆盖为失败结算
        UpstreamAttemptControl ctrlOk = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-fb-ok")).thenReturn(ctrlOk);
        when(providerAdapter.forward(any())).thenReturn("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}");

        LlmBlockingExecutionPipeline.BlockingExecutionResult okRes = pipeline.executeWithFallback(
                ctx, tenant, primary, primaryCtx,
                "{\"model\":\"primary-m\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS, "req-fb-ok", 1000L);
        assertSame(primary, okRes.actualService());
        assertEquals("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}", okRes.response());
        verify(budgets).finalizing("req-fb-ok");
        verify(budgets, never()).noteFailure(eq("req-fb-ok"), anyString(), anyString());
        verify(publisher, never()).settleRejectedAttempt(any(), any(), any(), eq("req-fb-ok"), anyLong(), any());

        // 2. 首次可安全重试失败且遥测失败记账抛异常 -> 不阻断同模型重试，第二次成功返回
        UpstreamAttemptControl ctrlRetry1 = mock(UpstreamAttemptControl.class);
        UpstreamAttemptControl ctrlRetry2 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-fb-retry")).thenReturn(ctrlRetry1, ctrlRetry2);
        when(providerAdapter.forward(any()))
                .thenThrow(new UpstreamFailureException(
                        "connect reset", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true,
                        UpstreamExecutionOutcome.NOT_SENT, true, 503, null))
                .thenReturn("{\"choices\":[{\"message\":{\"content\":\"retried-ok\"}}]}");

        LlmBlockingExecutionPipeline.BlockingExecutionResult retryRes = pipeline.executeWithFallback(
                ctx, tenant, primary, primaryCtx,
                "{\"model\":\"primary-m\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS, "req-fb-retry", 1000L);
        assertEquals("{\"choices\":[{\"message\":{\"content\":\"retried-ok\"}}]}", retryRes.response());
        verify(budgets).finalizing("req-fb-retry");
        verify(budgets, never()).noteFailure(eq("req-fb-retry"), anyString(), anyString());
    }

    @Test
    void stripsPromptCacheKeyForNonWhitelistProvidersEvenWhenMaxOutputNullAndInvalidWhilePreservingAuditBody() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(tenant);

        // 1. maxOutputTokens=null 且 prompt_cache_key 非法（数字 123）-> Anthropic/DeepSeek 必须无条件剥离，OpenAI 保留
        LlmServiceDO anthropic = service(701L, "claude", null);
        anthropic.setProvider("anthropic");
        LlmServiceDO deepseek = service(702L, "ds", null);
        deepseek.setProvider("deepseek");
        LlmServiceDO openai = service(703L, "oai", null);
        openai.setProvider("openai");

        String rawInvalidPck = "{\"model\":\"auto\",\"prompt_cache_key\":123,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        String outAnthropic = guard.prepareAutoOutboundBody(
                anthropic, UpstreamProtocol.ANTHROPIC_MESSAGES, rawInvalidPck, ModelOperation.CHAT_COMPLETIONS);
        String outDeepseek = guard.prepareAutoOutboundBody(
                deepseek, UpstreamProtocol.OPENAI_COMPAT, rawInvalidPck, ModelOperation.CHAT_COMPLETIONS);
        String outOpenAi = guard.prepareAutoOutboundBody(
                openai, UpstreamProtocol.OPENAI_COMPAT, rawInvalidPck, ModelOperation.CHAT_COMPLETIONS);
        assertFalse(JSON.parseObject(outAnthropic).containsKey("prompt_cache_key"));
        assertFalse(JSON.parseObject(outDeepseek).containsKey("prompt_cache_key"));
        assertTrue(JSON.parseObject(outOpenAi).containsKey("prompt_cache_key"));

        // 2. 流式转发命中非白名单厂商时：出站 ForwardContext 剥离 prompt_cache_key，审计仍保留原始入站请求体（FINDING-04）
        SmartModelRouter mockRouter = mock(SmartModelRouter.class);
        String rawValidPck = "{\"model\":\"auto\",\"stream\":true,\"prompt_cache_key\":\"sess-keep-audit\","
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.CHAT_COMPLETIONS), eq(rawValidPck),
                eq("auto"), eq(RouteRequestOptions.EMPTY), any(), eq(false)))
                .thenReturn(buildPlan(List.of(deepseek), 2));
        LlmStreamForwardOrchestrator streamOrch = new LlmStreamForwardOrchestrator(
                modelResolver, providerAdapter, mock(LlmServiceMapper.class),
                rateLimiter, circuitBreaker, new UsageNormalizerRegistry(List.of()),
                budgets, new LlmUpstreamProperties(), guard, publisher);
        streamOrch.setSmartModelRouter(mockRouter);
        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);
        ArgumentCaptor<ForwardContext> forwardCap = ArgumentCaptor.forClass(ForwardContext.class);
        when(providerAdapter.stream(forwardCap.capture())).thenReturn(Flux.just(
                ServerSentEvent.builder("{\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}").build(),
                ServerSentEvent.builder("[DONE]").build()));

        StreamForwardResult res = streamOrch.chatCompletionStreamWithHeaders(
                ctx, rawValidPck, RouteRequestOptions.EMPTY, "req-pck-stream", Instant.now());
        res.stream().collectList().block();

        assertFalse(JSON.parseObject(forwardCap.getValue().getBody()).containsKey("prompt_cache_key"),
                "非白名单厂商出站请求体必须剥离 prompt_cache_key");
        verify(publisher).publishAuditStream(eq(ctx), eq(tenant), eq(deepseek), eq(rawValidPck),
                any(), eq("req-pck-stream"), anyLong(), any(), eq("SUCCESS"), any(), any(), any());
    }

    @Test
    void pinnedResponsesExecutionForbidsFailoverAndTranslatesRateLimitBudget404And429Accurately() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(tenant);
        SmartModelRouter mockRouter = mock(SmartModelRouter.class);
        when(mockRouter.defaultRateLimitCooldownSeconds()).thenReturn(20L);
        pipeline.setSmartModelRouter(mockRouter);

        LlmServiceDO m1 = service(801L, "pinned-m1", 1024L);
        LlmServiceDO m2 = service(802L, "never-failover-m2", 1024L);
        RoutingPlan pinnedPlan = buildPinnedPlan(List.of(m1, m2), "resp_chain_1");
        String body = "{\"model\":\"auto\",\"previous_response_id\":\"resp_chain_1\",\"input\":\"next\"}";
        Instant at45s = Instant.parse("2026-12-31T10:00:45Z");

        // 1. 熔断打开 -> 直接抛 400 A000816，严禁切换 m2
        when(circuitBreaker.isOpen("801")).thenReturn(true);
        ClientException cbEx = assertThrows(ClientException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, pinnedPlan, body, ModelOperation.RESPONSES, "req-pin-cb", at45s));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE.code(), cbEx.getErrorCode());
        verify(providerAdapter, never()).forward(any());

        // 2. 模型限流饱和 -> 直接抛 429 A000814 + 动态 Retry-After=15s
        when(circuitBreaker.isOpen("801")).thenReturn(false);
        when(rateLimiter.tryAcquireModel(eq(801L), any(), any())).thenReturn(false);
        RouteRateLimitException rlEx = assertThrows(RouteRateLimitException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, pinnedPlan, body, ModelOperation.RESPONSES, "req-pin-rl", at45s));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_RATE_LIMITED.code(), rlEx.getErrorCode());
        assertEquals(15L, rlEx.getRetryAfterSeconds());

        // 3. permit 阶段单模型 LLM 预算超限 -> 必须 noteFailure + abandon 防预算占位泄露，并抛 400 A000816
        when(rateLimiter.tryAcquireModel(eq(801L), any(), any())).thenReturn(true);
        UpstreamAttemptControl ctrlBudget = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-pin-budget")).thenReturn(ctrlBudget);
        doThrow(budgetException("LLM")).when(budgets).permit(ctx, 801L, "req-pin-budget", ctrlBudget);
        ClientException budgetEx = assertThrows(ClientException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, pinnedPlan, body, ModelOperation.RESPONSES, "req-pin-budget", at45s));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE.code(), budgetEx.getErrorCode());
        verify(budgets).abandon(ctx, "req-pin-budget");

        // 4. 同步穿透遇上游实时 429 -> 仅结算 1 次 REJECTED 失败证据、置本地 429 冷却，抛 429 A000814(retryAfter=20s)
        UpstreamAttemptControl ctrl429 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-pin-429")).thenReturn(ctrl429);
        doThrow(new UpstreamFailureException(
                "rate limited", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true,
                UpstreamExecutionOutcome.REJECTED, true, 429, null))
                .when(providerAdapter).forward(any());
        RouteRateLimitException up429 = assertThrows(RouteRateLimitException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, pinnedPlan, body, ModelOperation.RESPONSES, "req-pin-429", at45s));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_RATE_LIMITED.code(), up429.getErrorCode());
        assertEquals(20L, up429.getRetryAfterSeconds());
        assertEquals(CooldownReason.RATE_LIMIT, metricsTracker.snapshot(801L).cooldownReason());
        verify(publisher, times(1)).publishFailureUsage(eq(ctx), eq(tenant), eq(m1), eq("req-pin-429"),
                anyLong(), eq(ModelOperation.RESPONSES), any(), any());
        verify(publisher, never()).settleRejectedAttempt(any(), any(), any(), eq("req-pin-429"), anyLong(), any(), any(), any());

        // 5. 同步穿透遇上游实时 404 -> 调用 onPinnedResponsesUpstream404 清理失效绑定，且零 failover
        UpstreamAttemptControl ctrl404 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-pin-404")).thenReturn(ctrl404);
        doThrow(new UpstreamFailureException(
                "not found", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, false,
                UpstreamExecutionOutcome.REJECTED, false, 404, null))
                .when(providerAdapter).forward(any());
        assertThrows(UpstreamFailureException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, pinnedPlan, body, ModelOperation.RESPONSES, "req-pin-404", at45s));
        verify(mockRouter).onPinnedResponsesUpstream404(ctx, tenant, pinnedPlan);

        // 6. 流式强绑定序言与运行期校验：prepareStream 单模型预算必须 abandon + 400 A000816；流期 404 清绑定；流期 429 立即置冷却
        LlmStreamForwardOrchestrator streamOrch = new LlmStreamForwardOrchestrator(
                modelResolver, providerAdapter, mock(LlmServiceMapper.class),
                rateLimiter, circuitBreaker, new UsageNormalizerRegistry(List.of()),
                budgets, new LlmUpstreamProperties(), guard, publisher);
        streamOrch.setSmartModelRouter(mockRouter);
        streamOrch.setMetricsTracker(metricsTracker);
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.RESPONSES), anyString(),
                eq("auto"), any(), any(), eq(false))).thenReturn(pinnedPlan);

        doThrow(budgetException("LLM")).when(budgets).prepareStream(ctx, 801L, "req-stream-pin-budget");
        ClientException streamBudgetEx = assertThrows(ClientException.class, () -> streamOrch.responsesStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"previous_response_id\":\"resp_chain_1\",\"input\":\"next\"}",
                RouteRequestOptions.EMPTY, "req-stream-pin-budget", at45s));
        assertEquals(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE.code(), streamBudgetEx.getErrorCode());
        verify(budgets).abandon(ctx, "req-stream-pin-budget");

        org.mockito.Mockito.clearInvocations(mockRouter);
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.RESPONSES), anyString(),
                eq("auto"), any(), any(), eq(false))).thenReturn(pinnedPlan);
        when(providerAdapter.stream(any())).thenReturn(Flux.error(new UpstreamFailureException(
                "not found", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, false,
                UpstreamExecutionOutcome.REJECTED, false, 404, null)));
        StreamForwardResult stream404 = streamOrch.responsesStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"previous_response_id\":\"resp_chain_1\",\"input\":\"next\"}",
                RouteRequestOptions.EMPTY, "req-stream-pin-404", at45s);
        assertThrows(UpstreamFailureException.class, () -> stream404.stream().collectList().block());
        verify(mockRouter).onPinnedResponsesUpstream404(ctx, tenant, pinnedPlan);
    }

    @Test
    void invalidatesStickyAnchorOnMultiCandidateFailure401EmbeddedStreamErrorAndEarlyEofButNotClient400OrCancel() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(tenant);
        SmartModelRouter mockRouter = mock(SmartModelRouter.class);
        pipeline.setSmartModelRouter(mockRouter);

        LlmServiceDO anchorA = service(901L, "anchor-a", 1024L);
        LlmServiceDO peerB = service(902L, "peer-b", 1024L);
        RoutingPlan stickyPlan = buildStickyPlan(List.of(anchorA, peerB), 901L, 3L);

        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);

        // 1. 同步：原粘性 A 遇 503，切 B 也遇 503 全耗尽 -> stickyAnchorUnhealthy 必须为 true（不能被 B 覆盖遗失）
        UpstreamAttemptControl c1 = mock(UpstreamAttemptControl.class);
        UpstreamAttemptControl c2 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-inv-both")).thenReturn(c1, c2);
        when(budgets.hasUpstream("req-inv-both")).thenReturn(true);
        doThrow(new UpstreamFailureException(
                "503", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true, UpstreamExecutionOutcome.NOT_SENT, true, 503, null))
                .when(providerAdapter).forward(any());
        assertThrows(UpstreamFailureException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, stickyPlan, "{\"model\":\"auto\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS, "req-inv-both", Instant.EPOCH));
        verify(mockRouter).onAutoExecutionFailure(ctx, tenant, stickyPlan, true);

        // 2. 同步：401 凭证失败虽 upstreamHealthFailure=false，仍必须触发墓碑失效
        org.mockito.Mockito.clearInvocations(mockRouter);
        UpstreamAttemptControl c401 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-inv-401")).thenReturn(c401);
        doThrow(new UpstreamFailureException(
                "401", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, false, UpstreamExecutionOutcome.REJECTED, false, 401, null))
                .when(providerAdapter).forward(any());
        assertThrows(UpstreamFailureException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, stickyPlan, "{\"model\":\"auto\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS, "req-inv-401", Instant.EPOCH));
        verify(mockRouter).onAutoExecutionFailure(ctx, tenant, stickyPlan, true);

        // 3. 同步：客户端 400 参数错不触发墓碑失效（stickyAnchorUnhealthy = false）
        org.mockito.Mockito.clearInvocations(mockRouter);
        UpstreamAttemptControl c400 = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-inv-400")).thenReturn(c400);
        doThrow(new UpstreamFailureException(
                "400", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, false, UpstreamExecutionOutcome.REJECTED, false, 400, null))
                .when(providerAdapter).forward(any());
        assertThrows(UpstreamFailureException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, stickyPlan, "{\"model\":\"auto\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS, "req-inv-400", Instant.EPOCH));
        verify(mockRouter).onAutoExecutionFailure(ctx, tenant, stickyPlan, false);

        // 4. 流式：Chat 内嵌 error 帧落入 doOnComplete -> 触发失效；Responses 早断流无终态帧 -> 触发失效；doOnCancel 不触发失效
        LlmStreamForwardOrchestrator streamOrch = new LlmStreamForwardOrchestrator(
                modelResolver, providerAdapter, mock(LlmServiceMapper.class),
                rateLimiter, circuitBreaker, new UsageNormalizerRegistry(List.of()),
                budgets, new LlmUpstreamProperties(), guard, publisher);
        streamOrch.setSmartModelRouter(mockRouter);

        org.mockito.Mockito.clearInvocations(mockRouter);
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.CHAT_COMPLETIONS), anyString(),
                eq("auto"), any(), any(), eq(false))).thenReturn(stickyPlan);
        when(providerAdapter.stream(any())).thenReturn(Flux.just(
                ServerSentEvent.builder("{\"error\":{\"message\":\"upstream err\"}}").event("error").build(),
                ServerSentEvent.builder("[DONE]").build()));
        streamOrch.chatCompletionStreamWithHeaders(ctx, "{\"model\":\"auto\",\"stream\":true,\"messages\":[]}",
                RouteRequestOptions.EMPTY, "req-stream-emb-err", Instant.now()).stream().collectList().block();
        verify(mockRouter).onAutoExecutionFailure(ctx, tenant, stickyPlan, true);

        org.mockito.Mockito.clearInvocations(mockRouter);
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.RESPONSES), anyString(),
                eq("auto"), any(), any(), eq(false))).thenReturn(stickyPlan);
        when(providerAdapter.stream(any())).thenReturn(Flux.just(
                ServerSentEvent.builder("{\"type\":\"response.created\"}").event("response.created").build()));
        streamOrch.responsesStreamWithHeaders(ctx, "{\"model\":\"auto\",\"stream\":true,\"input\":\"hi\"}",
                RouteRequestOptions.EMPTY, "req-resp-early-eof", Instant.now()).stream().collectList().block();
        verify(mockRouter).onAutoExecutionFailure(ctx, tenant, stickyPlan, true);

        // 客户端主动取消（take(1)）不触发锚点失效
        org.mockito.Mockito.clearInvocations(mockRouter);
        when(providerAdapter.stream(any())).thenReturn(Flux.just(
                ServerSentEvent.builder("{\"type\":\"response.created\"}").event("response.created").build(),
                ServerSentEvent.builder("{\"type\":\"response.output_text.delta\"}").event("response.output_text.delta").build()));
        streamOrch.responsesStreamWithHeaders(ctx, "{\"model\":\"auto\",\"stream\":true,\"input\":\"hi\"}",
                RouteRequestOptions.EMPTY, "req-resp-cancel", Instant.now()).stream().take(1).blockLast();
        verify(mockRouter, never()).onAutoExecutionFailure(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void metricsTrackerIsolatesTtftSamplesTracksCooldownReasonAndParses8To10ElementLuaResults() {
        ModelRuntimeMetricsTracker tracker = new ModelRuntimeMetricsTracker(new LlmRoutingProperties(), null);
        // 同步成功不增加 ttftSamples
        tracker.recordSuccess(51L, 0L, 400L);
        tracker.recordSuccess(51L, 0L, 500L);
        assertEquals(2L, tracker.snapshot(51L).samples());
        assertEquals(0L, tracker.snapshot(51L).ttftSamples());
        // 流式成功增加 ttftSamples
        tracker.recordSuccess(51L, 180L, 600L);
        assertEquals(3L, tracker.snapshot(51L).samples());
        assertEquals(1L, tracker.snapshot(51L).ttftSamples());

        // 冷却原因分类与优先级合并
        tracker.recordFailure(52L, new UpstreamFailureException(
                "429", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true, UpstreamExecutionOutcome.REJECTED, true, 429, null));
        assertEquals(CooldownReason.RATE_LIMIT, tracker.snapshot(52L).cooldownReason());
        tracker.recordFailure(52L, new UpstreamFailureException(
                "401", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, false, UpstreamExecutionOutcome.REJECTED, false, 401, null));
        assertEquals(CooldownReason.AUTH_FAILURE, tracker.snapshot(52L).cooldownReason());

        // 10 元素 Lua 返回精确解析 ttftSamples 与 cdReason
        org.springframework.data.redis.core.StringRedisTemplate redis =
                mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        long now = System.currentTimeMillis();
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of("220", "700", "10", "1", "0.9091", String.valueOf(now + 15_000L),
                        String.valueOf(now + 15_000L), String.valueOf(now), "4", "RATE_LIMIT"));
        ModelRuntimeMetricsTracker luaTracker = new ModelRuntimeMetricsTracker(new LlmRoutingProperties(), redis);
        luaTracker.recordSuccess(53L, 200L, 650L);
        luaTracker.flushDirtyMetricsToRedis();
        ModelRuntimeMetricsTracker.TelemetryView snap = luaTracker.snapshot(53L);
        assertEquals(4L, snap.ttftSamples());
        assertEquals(CooldownReason.RATE_LIMIT, snap.cooldownReason());
    }

    @Test
    void streamPreambleAnchorRejectionPropagatesToBackupStreamFailureAndSubscribeErrorWhileIncompatDoesNotTombstone() {
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L);
        TenantSnapshot tenant = standardTenant();
        when(tenantAccess.requireActiveTenant(10L)).thenReturn(tenant);
        SmartModelRouter mockRouter = mock(SmartModelRouter.class);
        pipeline.setSmartModelRouter(mockRouter);

        LlmServiceDO anchorA = service(911L, "anchor-a", 1024L);
        LlmServiceDO peerB = service(912L, "peer-b", 1024L);
        RoutingPlan healthyAnchorPlan = buildStickyPlan(List.of(anchorA, peerB), 911L, 5L);

        LlmStreamForwardOrchestrator streamOrch = new LlmStreamForwardOrchestrator(
                modelResolver, providerAdapter, mock(LlmServiceMapper.class),
                rateLimiter, circuitBreaker, new UsageNormalizerRegistry(List.of()),
                budgets, new LlmUpstreamProperties(), guard, publisher);
        streamOrch.setSmartModelRouter(mockRouter);

        // 1. 流式 Chat：序言阶段锚点 A 熔断打开 -> 切备模 B -> 备模 B 流期 doOnError -> 必须透传 preambleAnchorUnhealthy=true 墓碑失效 A
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.CHAT_COMPLETIONS), anyString(),
                eq("auto"), any(), any(), eq(false))).thenReturn(healthyAnchorPlan);
        when(circuitBreaker.isOpen("911")).thenReturn(true);
        when(circuitBreaker.isOpen("912")).thenReturn(false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);
        when(providerAdapter.stream(any())).thenReturn(Flux.error(new UpstreamFailureException(
                "503", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true, UpstreamExecutionOutcome.NOT_SENT, true, 503, null)));

        StreamForwardResult chatBackupErr = streamOrch.chatCompletionStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"messages\":[]}",
                RouteRequestOptions.EMPTY, "req-stream-preamble-err", Instant.now());
        assertThrows(UpstreamFailureException.class, () -> chatBackupErr.stream().collectList().block());
        verify(mockRouter).onAutoExecutionFailure(ctx, tenant, healthyAnchorPlan, true);

        // 2. 流式 Responses：序言阶段锚点 A 限流被拒 -> 切备模 B -> 备模 B 内嵌 response.failed -> 仍须墓碑失效 A
        org.mockito.Mockito.clearInvocations(mockRouter);
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.RESPONSES), anyString(),
                eq("auto"), any(), any(), eq(false))).thenReturn(healthyAnchorPlan);
        when(circuitBreaker.isOpen(anyString())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(eq(911L), any(), any())).thenReturn(false);
        when(rateLimiter.tryAcquireModel(eq(912L), any(), any())).thenReturn(true);
        when(providerAdapter.stream(any())).thenReturn(Flux.just(
                ServerSentEvent.builder("{\"type\":\"response.failed\",\"response\":{\"status\":\"failed\"}}")
                        .event("response.failed").build()));

        StreamForwardResult respBackupFailed = streamOrch.responsesStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"input\":\"hi\"}",
                RouteRequestOptions.EMPTY, "req-resp-preamble-failed", Instant.now());
        respBackupFailed.stream().collectList().block();
        verify(mockRouter).onAutoExecutionFailure(ctx, tenant, healthyAnchorPlan, true);

        // 3. 流式 Flux.defer 内 costBudgetService.subscribe 抛错时，若序言已确认锚点故障也必须触发墓碑失效
        org.mockito.Mockito.clearInvocations(mockRouter);
        doThrow(new RuntimeException("subscribe failed")).when(budgets).subscribe("req-subscribe-err");
        StreamForwardResult subErr = streamOrch.chatCompletionStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"messages\":[]}",
                RouteRequestOptions.EMPTY, "req-subscribe-err", Instant.now());
        assertThrows(RuntimeException.class, () -> subErr.stream().collectList().block());
        verify(budgets).abandon(ctx, "req-subscribe-err");
        verify(mockRouter).onAutoExecutionFailure(ctx, tenant, healthyAnchorPlan, true);
        org.mockito.Mockito.doNothing().when(budgets).subscribe(anyString());

        // 4. 单轮能力/质量不兼容（migrationReason=UNAVAILABLE 但 stickyAnchorUnhealthy=false）：
        //    同步与流式备模 B 失败时均严禁墓碑健康锚点 A
        org.mockito.Mockito.clearInvocations(mockRouter);
        RoutingPlan base = buildPlan(List.of(peerB), 2);
        RoutingPlan incompatPlan = new RoutingPlan(
                base.requestedModel(), base.effectiveStrategy(), base.effectiveWeights(),
                base.assessment(), base.requestProfile(), base.policy(), base.candidates(), base.rejected(),
                base.routeLatencyMs(), null, false, false,
                new SessionIdentity(SessionIdentity.Source.PROMPT_CACHE_KEY, "pck-incompat", false),
                new StickyAnchorState(911L, 2, 5L, 0, 1_000L), StickyMigrationReason.UNAVAILABLE,
                0.0D, 0L, false);
        when(rateLimiter.tryAcquireModel(anyLong(), any(), any())).thenReturn(true);
        UpstreamAttemptControl ctrl = mock(UpstreamAttemptControl.class);
        when(budgets.attempt("req-incompat-sync")).thenReturn(ctrl);
        when(budgets.hasUpstream("req-incompat-sync")).thenReturn(true);
        doThrow(new UpstreamFailureException(
                "503", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true, UpstreamExecutionOutcome.NOT_SENT, true, 503, null))
                .when(providerAdapter).forward(any());
        assertThrows(UpstreamFailureException.class, () -> pipeline.executeAutoCandidates(
                ctx, tenant, incompatPlan, "{\"model\":\"auto\",\"messages\":[]}",
                ModelOperation.CHAT_COMPLETIONS, "req-incompat-sync", Instant.EPOCH));
        verify(mockRouter).onAutoExecutionFailure(ctx, tenant, incompatPlan, false);

        org.mockito.Mockito.clearInvocations(mockRouter);
        when(mockRouter.plan(eq(ctx), eq(tenant), eq(ModelOperation.CHAT_COMPLETIONS), anyString(),
                eq("auto"), any(), any(), eq(false))).thenReturn(incompatPlan);
        when(providerAdapter.stream(any())).thenReturn(Flux.error(new UpstreamFailureException(
                "503", LlmForwardErrorCodeEnum.UPSTREAM_ERROR, true, UpstreamExecutionOutcome.NOT_SENT, true, 503, null)));
        StreamForwardResult streamIncompatErr = streamOrch.chatCompletionStreamWithHeaders(
                ctx, "{\"model\":\"auto\",\"stream\":true,\"messages\":[]}",
                RouteRequestOptions.EMPTY, "req-incompat-stream", Instant.now());
        assertThrows(UpstreamFailureException.class, () -> streamIncompatErr.stream().collectList().block());
        verify(mockRouter).onAutoExecutionFailure(ctx, tenant, incompatPlan, false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void crossInstanceTelemetryMergeDecouplesTtftSamplesFromTotalSuccessCountBidirectionally() {
        long now = System.currentTimeMillis();

        // 场景 A：实例 1 有 20 次同步 + 1 次慢流式毛刺(4500ms)，远端集群有 5 次健康流式样本(800ms)
        // -> ttftSamples(5 > 1) 必须采用远端健康 TTFT(800ms)，同时 e2e 按 successCount(21 > 5) 保留本地 E2E
        org.springframework.data.redis.core.StringRedisTemplate redisA =
                mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        Map<String, String> remoteHashA = Map.of(
                "ttft", "800",
                "e2e", "1500",
                "succ", "5",
                "fail", "0",
                "sr", "1.0",
                "ttftSamples", "5",
                "updatedAt", String.valueOf(now)
        );
        when(redisA.executePipelined(any(org.springframework.data.redis.core.SessionCallback.class)))
                .thenReturn(List.of(remoteHashA));
        ModelRuntimeMetricsTracker trackerA = new ModelRuntimeMetricsTracker(new LlmRoutingProperties(), redisA);
        for (int i = 0; i < 20; i++) {
            trackerA.recordSuccess(61L, 0L, 600L);
        }
        trackerA.recordSuccess(61L, 4_500L, 600L);

        ModelRuntimeMetricsTracker.TelemetryView viewA = trackerA.snapshot(61L);
        assertEquals(6L, viewA.ttftSamples());
        assertEquals(800.0D, viewA.ewmaTtftMs(), 0.01D, "远端多样本流式 TTFT 不应被本地单次毛刺覆盖");
        assertEquals(600.0D, viewA.ewmaE2eMs(), 0.01D, "本地总成功数更高时 E2E 仍保持本地值");

        // 场景 B（反向）：本地有 10 次健康流式(800ms)，远端有 50 次同步 + 1 次慢流式毛刺(4500ms)
        // -> 本地 ttftSamples(10 > 1) 必须保留本地健康 TTFT(800ms)，同时 e2e 按 successCount(51 > 10) 采用远端 E2E
        org.springframework.data.redis.core.StringRedisTemplate redisB =
                mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        Map<String, String> remoteHashB = Map.of(
                "ttft", "4500",
                "e2e", "900",
                "succ", "51",
                "fail", "0",
                "sr", "1.0",
                "ttftSamples", "1",
                "updatedAt", String.valueOf(now)
        );
        when(redisB.executePipelined(any(org.springframework.data.redis.core.SessionCallback.class)))
                .thenReturn(List.of(remoteHashB));
        ModelRuntimeMetricsTracker trackerB = new ModelRuntimeMetricsTracker(new LlmRoutingProperties(), redisB);
        for (int i = 0; i < 10; i++) {
            trackerB.recordSuccess(62L, 800L, 1_400L);
        }

        ModelRuntimeMetricsTracker.TelemetryView viewB = trackerB.snapshot(62L);
        assertEquals(11L, viewB.ttftSamples());
        assertEquals(800.0D, viewB.ewmaTtftMs(), 0.01D, "远端高同步数下的单次流式毛刺不得覆盖本地多样本健康 TTFT");
        assertEquals(900.0D, viewB.ewmaE2eMs(), 0.01D);
    }

    private RoutingPlan buildPinnedPlan(List<LlmServiceDO> services, String prevRespId) {
        RoutingPlan base = buildPlan(services, 3);
        return new RoutingPlan(
                base.requestedModel(), base.effectiveStrategy(), base.effectiveWeights(),
                base.assessment(), base.requestProfile(), base.policy(), base.candidates(), base.rejected(),
                base.routeLatencyMs(), null, true, true,
                new SessionIdentity(SessionIdentity.Source.PREVIOUS_RESPONSE_ID, prevRespId, false),
                StickyAnchorState.EMPTY, StickyMigrationReason.NONE, 0.0D, 0L);
    }

    private RoutingPlan buildStickyPlan(List<LlmServiceDO> services, long anchorSid, long gen) {
        RoutingPlan base = buildPlan(services, 3);
        return new RoutingPlan(
                base.requestedModel(), base.effectiveStrategy(), base.effectiveWeights(),
                base.assessment(), base.requestProfile(), base.policy(), base.candidates(), base.rejected(),
                base.routeLatencyMs(), null, true, false,
                new SessionIdentity(SessionIdentity.Source.PROMPT_CACHE_KEY, "pck-1", false),
                new StickyAnchorState(anchorSid, 1, gen, 0, 1_000L), StickyMigrationReason.NONE, 0.0D, 0L);
    }

    private TenantSnapshot standardTenant() {
        return new TenantSnapshot(10L, "team", "TEAM", TenantPlanTier.STANDARD, 1L, 1L, 1, 600, 100_000, 1, 1, 1);
    }

    private LlmServiceDO service(Long id, String name, Long maxOut) {
        LlmServiceDO s = LlmServiceDO.builder()
                .serviceId(id).tenantId(10L).name(name).provider("openai").modelName("gpt-4o-mini")
                .apiKey("enc").apiUrl("https://api.example.invalid").status(1).maxOutputTokens(maxOut).build();
        s.setDelFlag(0);
        return s;
    }

    private RoutingPlan buildPlan(List<LlmServiceDO> services, int maxFailover) {
        List<RoutingPlan.PlannedCandidate> list = services.stream().map(s -> {
            RouteCandidateDescriptor desc = new RouteCandidateDescriptor(
                    s.getServiceId(), s.getName(), s.getProvider(), s.getModelName(), null,
                    128_000L, s.getMaxOutputTokens(), null, null,
                    Map.of(ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT),
                    Set.of(), true, null, null, null, null, 0);
            MultiObjectiveRouteScorer.ScoredCandidate scored = new MultiObjectiveRouteScorer.ScoredCandidate(
                    desc, new ModelCapabilityProfile(2, 80, 80, 80, 80, 0, "CATALOG"),
                    80D, 1D, false, 0.8D, 0.8D, 0.8D, 1.0D, 0D, 0.85D, false, false);
            return new RoutingPlan.PlannedCandidate(s, UpstreamProtocol.OPENAI_COMPAT, scored);
        }).toList();
        RoutePolicyConfig policy = new RoutePolicyConfig(
                true, RouteStrategy.BALANCED, null, true, 1800, maxFailover,
                com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy.MEDIAN_FALLBACK,
                false, 1L, true);
        return new RoutingPlan(
                "auto", RouteStrategy.BALANCED, RouteStrategy.BALANCED.defaultWeights(),
                new ComplexityAssessment(ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.9D, false),
                new RequestFeatureExtractor().extract(
                        "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                        ModelOperation.CHAT_COMPLETIONS),
                policy, list, List.of(), 2L, null, false);
    }

    private CostLimitExceededException budgetException(String scope) {
        ApiKeyCostStatusRespDTO.Hit hit = new ApiKeyCostStatusRespDTO.Hit(
                scope, "DAY", "2026-12-28T00:00:00+08:00");
        return new CostLimitExceededException(new CostBudgetDecision(List.of(hit), false));
    }
}
