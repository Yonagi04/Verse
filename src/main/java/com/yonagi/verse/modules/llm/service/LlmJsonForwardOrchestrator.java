package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * 同步阻塞 JSON 协议族编排器（覆盖 Chat、Responses、Embeddings、Images、Rerank 与 Preflight）。
 */
@Component
@RequiredArgsConstructor
public class LlmJsonForwardOrchestrator {

    private final ModelResolver modelResolver;
    private final InvocationBudgetPort costBudgetService;
    private final LlmForwardGuard guard;
    private final LlmBlockingExecutionPipeline blockingPipeline;
    private final LlmUsageAuditPublisher usageAuditPublisher;

    public void preflight(UserContext ctx, ModelOperation operation, String body) {
        TenantSnapshot tenant = guard.requireTenant(ctx);
        String model = guard.requireModelAlias(body);
        LlmServiceDO service = modelResolver.resolve(tenant.tenantId(), model);
        modelResolver.requireBinding(service, operation);
        guard.requirePlanAllows(tenant, operation, modelResolver.protocolFor(service, operation));
        guard.apiOutputBody(service, body, operation);
        costBudgetService.check(ctx, service.getServiceId());
    }

    public String jsonCompletion(UserContext ctx, ModelOperation operation, String body,
                                 String requestId, Instant requestStartedAt) {
        TenantSnapshot tenant = guard.requireTenant(ctx);
        String model = guard.requireModelAlias(body);

        LlmServiceDO primary = modelResolver.resolve(tenant.tenantId(), model);
        modelResolver.requireBinding(primary, operation);
        guard.requirePlanAllows(tenant, operation, modelResolver.protocolFor(primary, operation));
        guard.apiOutputBody(primary, body, operation);
        RateLimitContext primaryCtx = guard.buildRateContext(ctx, tenant, primary);

        long start = requestStartedAt.toEpochMilli();
        costBudgetService.begin(ctx, primary.getServiceId(), requestId, requestStartedAt);
        LlmBlockingExecutionPipeline.BlockingExecutionResult execution = blockingPipeline.executeWithFallback(
                ctx, tenant, primary, primaryCtx, body, operation, requestId, start);

        return usageAuditPublisher.settleAndPublish(ctx, tenant, execution.actualService(),
                execution.actualRateCtx(), body, execution.response(), requestId, start, operation);
    }
}
