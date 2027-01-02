package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.ForwardResult;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.service.routing.LlmRoutingShadowCoordinator;
import com.yonagi.verse.modules.llm.service.routing.RoutingPlan;
import com.yonagi.verse.modules.llm.service.routing.SmartModelRouter;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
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
    private SmartModelRouter smartModelRouter;
    private LlmRoutingShadowCoordinator shadowCoordinator;

    @Autowired(required = false)
    public void setSmartModelRouter(SmartModelRouter smartModelRouter) {
        this.smartModelRouter = smartModelRouter;
    }

    @Autowired(required = false)
    public void setShadowCoordinator(LlmRoutingShadowCoordinator shadowCoordinator) {
        this.shadowCoordinator = shadowCoordinator;
    }

    public void preflight(UserContext ctx, ModelOperation operation, String body) {
        preflight(ctx, operation, body, RouteRequestOptions.EMPTY);
    }

    /** 合并前快速校验；智能路由请求仅执行无状态门禁，不重复规划路由或锁单模型预算。 */
    public void preflight(UserContext ctx, ModelOperation operation, String body, RouteRequestOptions options) {
        TenantSnapshot tenant = guard.requireTenant(ctx);
        String model = guard.requireModelAlias(body);
        if (RouteAliasResolver.isReservedAlias(model)) {
            if (operation != ModelOperation.CHAT_COMPLETIONS && operation != ModelOperation.RESPONSES) {
                throw new ClientException("智能模型路由当前仅支持 Chat Completions 与 Responses 操作",
                        LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
            }
            if (smartModelRouter == null) {
                throw new ClientException(LlmForwardErrorCodeEnum.ROUTER_FAILED);
            }
            smartModelRouter.preflightAutoRequest(tenant, operation, body, model, options);
            return;
        }
        LlmServiceDO service = modelResolver.resolve(tenant.tenantId(), model);
        modelResolver.requireBinding(service, operation);
        guard.requirePlanAllows(tenant, operation, modelResolver.protocolFor(service, operation));
        guard.apiOutputBody(service, body, operation);
        costBudgetService.check(ctx, service.getServiceId());
    }

    public String jsonCompletion(UserContext ctx, ModelOperation operation, String body,
                                 String requestId, Instant requestStartedAt) {
        return jsonCompletionWithHeaders(ctx, operation, body, RouteRequestOptions.EMPTY,
                requestId, requestStartedAt).body();
    }

    /** 执行非流式 JSON 操作并返回响应正文及智能路由响应头元数据。 */
    public ForwardResult jsonCompletionWithHeaders(UserContext ctx, ModelOperation operation, String body,
                                                   RouteRequestOptions options, String requestId,
                                                   Instant requestStartedAt) {
        TenantSnapshot tenant = guard.requireTenant(ctx);
        String model = guard.requireModelAlias(body);

        if (RouteAliasResolver.isReservedAlias(model)) {
            if (operation != ModelOperation.CHAT_COMPLETIONS && operation != ModelOperation.RESPONSES) {
                throw new ClientException("智能模型路由当前仅支持 Chat Completions 与 Responses 操作",
                        LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
            }
            if (smartModelRouter == null) {
                throw new ClientException(LlmForwardErrorCodeEnum.ROUTER_FAILED);
            }
            RoutingPlan plan = smartModelRouter.plan(
                    ctx, tenant, operation, body, model, options, requestStartedAt, false);
            LlmBlockingExecutionPipeline.AutoBlockingExecutionResult execution =
                    blockingPipeline.executeAutoCandidates(
                            ctx, tenant, plan, body, operation, requestId, requestStartedAt);
            long start = requestStartedAt.toEpochMilli();
            LlmUsageAuditPublisher.SettlementResult settlement = usageAuditPublisher.settleAndPublishWithDetails(
                    ctx, tenant, execution.actualService(), execution.actualRateCtx(),
                    body, execution.response(), requestId, start, operation, execution.routeHeaders());
            String response = settlement != null ? settlement.response() : execution.response();
            smartModelRouter.onAutoExecutionSuccess(
                    ctx, tenant, plan, execution.actualService(), operation,
                    0L, execution.e2eMs(),
                    settlement == null ? null : settlement.responseEnvelope(),
                    settlement == null ? null : settlement.normalizedUsage());
            return new ForwardResult(response, execution.routeHeaders());
        }

        LlmServiceDO primary = modelResolver.resolve(tenant.tenantId(), model);
        modelResolver.requireBinding(primary, operation);
        guard.requirePlanAllows(tenant, operation, modelResolver.protocolFor(primary, operation));
        guard.apiOutputBody(primary, body, operation);
        RateLimitContext primaryCtx = guard.buildRateContext(ctx, tenant, primary);

        long start = requestStartedAt.toEpochMilli();
        costBudgetService.begin(ctx, primary.getServiceId(), requestId, requestStartedAt);
        LlmBlockingExecutionPipeline.BlockingExecutionResult execution = blockingPipeline.executeWithFallback(
                ctx, tenant, primary, primaryCtx, body, operation, requestId, start);

        String response = usageAuditPublisher.settleAndPublish(ctx, tenant, execution.actualService(),
                execution.actualRateCtx(), body, execution.response(), requestId, start, operation);
        if (shadowCoordinator != null) {
            shadowCoordinator.maybeSubmitShadow(ctx, tenant, operation, body,
                    execution.actualService().getServiceId(),
                    execution.actualService().getName(), requestId, requestStartedAt);
        }
        return new ForwardResult(response, null);
    }
}
