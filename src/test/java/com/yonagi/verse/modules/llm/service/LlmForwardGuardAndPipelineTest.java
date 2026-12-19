package com.yonagi.verse.modules.llm.service;

import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.UpstreamAttemptControl;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.FallbackExecutor;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.infra.config.LlmUpstreamProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.provider.ProviderAdapter;
import com.yonagi.verse.modules.llm.infra.resilience.Resilience4jTimeLimiter;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.UsageNormalizerRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmForwardGuardAndPipelineTest {

    @Test
    void apiOutputBodyInjectsDefaultCapAndRejectsExcessiveLimit() {
        LlmForwardGuard guard = new LlmForwardGuard(
                mock(TenantAccessPort.class), mock(AesUtil.class), mock(RateLimiter.class));
        LlmServiceDO service = LlmServiceDO.builder().maxOutputTokens(512L).build();

        String injected = guard.apiOutputBody(service, "{\"model\":\"gpt\"}", ModelOperation.CHAT_COMPLETIONS);
        assertEquals(512, JSON.parseObject(injected).getIntValue("max_tokens"));

        ClientException exceeded = assertThrows(ClientException.class, () -> guard.apiOutputBody(
                service, "{\"model\":\"gpt\",\"max_completion_tokens\":1024}", ModelOperation.CHAT_COMPLETIONS));
        assertEquals(LlmForwardErrorCodeEnum.OUTPUT_TOKEN_LIMIT_INVALID.code(), exceeded.getErrorCode());
    }

    @Test
    void executeWithFallbackReturnsFallbackAttributionOnFallbackSuccess() {
        ModelResolver modelResolver = mock(ModelResolver.class);
        ProviderAdapter providerAdapter = mock(ProviderAdapter.class);
        RateLimiter rateLimiter = mock(RateLimiter.class);
        CircuitBreaker circuitBreaker = mock(CircuitBreaker.class);
        FallbackExecutor fallbackExecutor = mock(FallbackExecutor.class);
        Resilience4jTimeLimiter timeLimiter = mock(Resilience4jTimeLimiter.class);
        InvocationBudgetPort budgets = mock(InvocationBudgetPort.class);
        LlmUsageAuditPublisher publisher = mock(LlmUsageAuditPublisher.class);
        LlmUpstreamProperties props = new LlmUpstreamProperties();
        props.setMaxRetries(0);
        LlmForwardGuard guard = new LlmForwardGuard(
                mock(TenantAccessPort.class), mock(AesUtil.class), rateLimiter);

        LlmBlockingExecutionPipeline pipeline = new LlmBlockingExecutionPipeline(
                modelResolver, providerAdapter, rateLimiter, circuitBreaker, fallbackExecutor,
                timeLimiter, new UsageNormalizerRegistry(List.of()), budgets, props, guard, publisher);

        LlmServiceDO primary = LlmServiceDO.builder()
                .serviceId(10L).tenantId(2L).name("alias").provider("openai").modelName("m1").status(1).build();
        primary.setDelFlag(0);
        LlmServiceDO fallback = LlmServiceDO.builder()
                .serviceId(11L).tenantId(2L).name("alias-fb").provider("openai").modelName("m2").status(1).build();
        fallback.setDelFlag(0);

        when(circuitBreaker.isOpen("10")).thenReturn(true);
        when(circuitBreaker.isOpen("11")).thenReturn(false);
        when(fallbackExecutor.resolveFallback(primary)).thenReturn(fallback);
        when(modelResolver.protocolFor(fallback, ModelOperation.CHAT_COMPLETIONS))
                .thenReturn(UpstreamProtocol.OPENAI_COMPAT);
        when(budgets.attempt(anyString())).thenReturn(mock(UpstreamAttemptControl.class));
        when(timeLimiter.execute(any(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Callable<String> callable = inv.getArgument(1);
            return callable.call();
        });
        when(providerAdapter.forward(any())).thenReturn("{\"choices\":[{\"message\":{\"content\":\"fb\"}}]}");

        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(2L).setApiKeyId(3L);
        TenantSnapshot tenant = new TenantSnapshot(2L, "team", "TEAM",
                com.yonagi.verse.modules.tenant.api.TenantPlanTier.STANDARD, 0L, 1L, 1, null, null, 0, 1, 0);
        RateLimitContext primaryCtx = guard.buildRateContext(ctx, tenant, primary);

        LlmBlockingExecutionPipeline.BlockingExecutionResult result = pipeline.executeWithFallback(
                ctx, tenant, primary, primaryCtx, "{\"model\":\"alias\"}",
                ModelOperation.CHAT_COMPLETIONS, "req-fb-1", System.currentTimeMillis());

        assertSame(fallback, result.actualService());
        assertEquals(11L, result.actualRateCtx().getServiceId());
        assertEquals("{\"choices\":[{\"message\":{\"content\":\"fb\"}}]}", result.response());
        verify(circuitBreaker).recordSuccess("11");
    }

    @Test
    void fallbackRespectsPlanGateAndProtocolAndSixArgOverloadForwards() {
        ModelResolver modelResolver = mock(ModelResolver.class);
        ProviderAdapter providerAdapter = mock(ProviderAdapter.class);
        RateLimiter rateLimiter = mock(RateLimiter.class);
        CircuitBreaker circuitBreaker = mock(CircuitBreaker.class);
        FallbackExecutor fallbackExecutor = mock(FallbackExecutor.class);
        Resilience4jTimeLimiter timeLimiter = mock(Resilience4jTimeLimiter.class);
        InvocationBudgetPort budgets = mock(InvocationBudgetPort.class);
        LlmUsageAuditPublisher publisher = mock(LlmUsageAuditPublisher.class);
        LlmUpstreamProperties props = new LlmUpstreamProperties();
        props.setMaxRetries(0);
        LlmForwardGuard guard = new LlmForwardGuard(
                mock(TenantAccessPort.class), mock(AesUtil.class), rateLimiter);
        LlmBlockingExecutionPipeline pipeline = new LlmBlockingExecutionPipeline(
                modelResolver, providerAdapter, rateLimiter, circuitBreaker, fallbackExecutor,
                timeLimiter, new UsageNormalizerRegistry(List.of()), budgets, props, guard, publisher);

        LlmServiceDO primary = LlmServiceDO.builder()
                .serviceId(10L).tenantId(2L).name("alias").provider("openai").modelName("m1").status(1).build();
        primary.setDelFlag(0);
        LlmServiceDO fallback = LlmServiceDO.builder()
                .serviceId(11L).tenantId(2L).name("alias-fb").provider("bedrock").modelName("m2").status(1).build();
        fallback.setDelFlag(0);
        when(circuitBreaker.isOpen("10")).thenReturn(true);
        when(fallbackExecutor.resolveFallback(primary)).thenReturn(fallback);

        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(2L).setApiKeyId(3L);

        // 1. FREE 租户不支持 Fallback，熔断打开时直接抛原始上游异常而不切换备用服务
        TenantSnapshot freeSnap = new TenantSnapshot(2L, "team", "TEAM",
                com.yonagi.verse.modules.tenant.api.TenantPlanTier.FREE, 0L, 1L, 1, null, null, 0, 1, 0);
        RateLimitContext freeCtx = guard.buildRateContext(ctx, freeSnap, primary);
        assertThrows(UpstreamFailureException.class, () ->
                pipeline.executeWithFallback(ctx, freeSnap, primary, freeCtx, "{\"model\":\"alias\"}",
                        ModelOperation.CHAT_COMPLETIONS, "req-free-fb", System.currentTimeMillis()));

        // 2. STANDARD 租户备用服务使用未授权协议（BEDROCK_CONVERSE）时被跳过
        TenantSnapshot stdSnap = new TenantSnapshot(2L, "team", "TEAM",
                com.yonagi.verse.modules.tenant.api.TenantPlanTier.STANDARD, 0L, 1L, 1, null, null, 0, 1, 0);
        when(modelResolver.protocolFor(fallback, ModelOperation.CHAT_COMPLETIONS))
                .thenReturn(UpstreamProtocol.BEDROCK_CONVERSE);
        RateLimitContext stdCtx = guard.buildRateContext(ctx, stdSnap, primary);
        assertThrows(UpstreamFailureException.class, () ->
                pipeline.executeWithFallback(ctx, stdSnap, primary, stdCtx, "{\"model\":\"alias\"}",
                        ModelOperation.CHAT_COMPLETIONS, "req-std-fb", System.currentTimeMillis()));

        // 3. 六参 forwardWithResilience 重载可正常转发
        when(circuitBreaker.isOpen("10")).thenReturn(false);
        when(modelResolver.protocolFor(primary, ModelOperation.CHAT_COMPLETIONS))
                .thenReturn(UpstreamProtocol.OPENAI_COMPAT);
        when(budgets.attempt(anyString())).thenReturn(mock(UpstreamAttemptControl.class));
        when(timeLimiter.execute(any(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Callable<String> callable = inv.getArgument(1);
            return callable.call();
        });
        when(providerAdapter.forward(any())).thenReturn("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}");
        String ok = pipeline.forwardWithResilience(primary, stdCtx, "{\"model\":\"alias\"}",
                ModelOperation.CHAT_COMPLETIONS, ctx, "req-direct");
        assertEquals("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}", ok);
    }
}
