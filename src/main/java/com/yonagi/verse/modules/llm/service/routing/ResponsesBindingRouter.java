package com.yonagi.verse.modules.llm.service.routing;

import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.RouteRateLimitException;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.routing.CandidateRuntimeSnapshot;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.CooldownReason;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestFeatureExtractor;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.RouteWeights;
import com.yonagi.verse.modules.llm.domain.routing.SessionIdentity;
import com.yonagi.verse.modules.llm.domain.routing.StickyAnchorState;
import com.yonagi.verse.modules.llm.domain.routing.StickyMigrationReason;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.routing.SessionStickinessStore;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Responses API {@code previous_response_id} 响应链强绑定路由器与生命周期管理器。
 *
 * <p>核心不变量：</p>
 * <ul>
 *     <li>强绑定不受租户软粘性开关控制，遇 Redis 故障严格 Fail-Closed（抛 503 {@code ROUTER_FAILED}），严禁跨模型切换；</li>
 *     <li>查绑成功后惰性调用 {@code PINNED_FAST_PATH} 分类（跳过 ONNX 推理），未命中/失败时零分类开销；</li>
 *     <li>核验模型 provider/modelName 配置漂移；自定义组校验显式成员归属，默认 {@code auto} 组关闭
 *     {@code participate_in_auto} 时按 Smooth Drain 收尾；</li>
 *     <li>跳过无锁软预算提示，将预算瞬时不可用交由执行期强一致路径精准区分 503/400；429 冷却或本分钟限流饱和返回带动态 {@code Retry-After} 的 429。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ResponsesBindingRouter {

    private static final long DEFAULT_RESPONSES_BINDING_TTL_SECONDS = 43_200L;

    private final LlmRoutingProperties properties;
    private final SessionStickinessStore stickinessStore;
    private final RouteCandidateSnapshotLoader snapshotLoader;
    private final HardConstraintFilter hardConstraintFilter;
    private final ModelCapabilityProfileResolver profileResolver;
    private final MultiObjectiveRouteScorer scorer;
    private final RoutingMetricsRecorder metricsRecorder;

    /** 判断平台级 Responses 响应链强绑定开关是否开启。 */
    public boolean isEnabled() {
        LlmRoutingProperties.Stickiness cfg = properties.getStickiness();
        return cfg == null || cfg.isResponsesBindingEnabled();
    }

    /**
     * 执行 Responses {@code previous_response_id} 强绑定直达规划，产出 {@code pinned=true} 的单候选执行计划。
     *
     * @param pinnedAssessmentSupplier 仅在 Redis 查绑成功后惰性触发的快速分类供应器（使用 {@code PINNED_FAST_PATH}）
     */
    public RoutingPlan planPinned(UserContext ctx,
                                  TenantSnapshot tenant,
                                  RouteAliasResolver.ResolvedRouteRequest resolved,
                                  RoutePolicyResolver.TargetGroupResolution target,
                                  RequestProfile requestProfile,
                                  SessionIdentity sessionIdentity,
                                  Supplier<ComplexityAssessment> pinnedAssessmentSupplier,
                                  Instant requestStartedAt,
                                  long startNanos) {
        RoutePolicyConfig policy = target.policy();
        boolean strategyOverridden = resolved.explicitStrategy() != null;
        RouteStrategy effectiveStrategy = strategyOverridden ? resolved.explicitStrategy() : policy.defaultStrategy();
        RouteWeights effectiveWeights = policy.resolveWeights(effectiveStrategy, strategyOverridden);

        if (sessionIdentity.isInvalidPreviousResponseId() || ctx == null || ctx.getApiKeyId() == null) {
            metricsRecorder.recordResponsesBinding("lookup", "miss");
            metricsRecorder.recordDecision(
                    "response_chain_not_found", effectiveStrategy.name(), "NONE", false, startNanos);
            throw new ClientException(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_NOT_FOUND);
        }

        Optional<SessionStickinessStore.ResponsesBinding> bindingOpt;
        try {
            bindingOpt = stickinessStore.lookupResponsesBinding(
                    tenant.tenantId(), ctx.getApiKeyId(), sessionIdentity.key());
        } catch (SessionStickinessStore.ResponsesBindingStoreException e) {
            // Responses 强绑定遇 Redis 异常严格 Fail-Closed，严禁盲切他模引发上下文错乱。
            metricsRecorder.recordResponsesBinding("lookup", "redis_error");
            metricsRecorder.recordDecision(
                    "response_chain_redis_error", effectiveStrategy.name(), "NONE", false, startNanos);
            throw new ClientException("查询响应链映射时存储暂不可用，为避免跨模型上下文错乱已中止转发，请稍后重试",
                    LlmForwardErrorCodeEnum.ROUTER_FAILED);
        }
        if (bindingOpt.isEmpty()) {
            metricsRecorder.recordResponsesBinding("lookup", "miss");
            metricsRecorder.recordDecision(
                    "response_chain_not_found", effectiveStrategy.name(), "NONE", false, startNanos);
            throw new ClientException(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_NOT_FOUND);
        }
        SessionStickinessStore.ResponsesBinding binding = bindingOpt.get();

        // 强绑定直达路径在查绑成功后惰性走 PINNED_FAST_PATH 跳过 ONNX 推理，零争抢省去最高 35ms 延迟。
        ComplexityAssessment assessment = pinnedAssessmentSupplier.get();

        Optional<RouteCandidateCacheReader.CachedCandidateEntry> boundEntryOpt =
                snapshotLoader.findCallableEntry(tenant.tenantId(), binding.serviceId());
        if (boundEntryOpt.isEmpty()) {
            metricsRecorder.recordResponsesBinding("lookup", "unavailable");
            metricsRecorder.recordDecision("response_chain_unavailable", effectiveStrategy.name(),
                    assessment.tier().name(), false, startNanos);
            throw new ClientException(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
        }
        RouteCandidateCacheReader.CachedCandidateEntry boundEntry = boundEntryOpt.get();

        // 校验原模型 provider 与 modelName 未发生配置漂移（防止改绑模型后错打原 responseId）。
        LlmServiceDO boundService = boundEntry.service();
        if (!matchesBoundConfig(binding, boundService)) {
            metricsRecorder.recordResponsesBinding("lookup", "unavailable");
            metricsRecorder.recordDecision("response_chain_unavailable", effectiveStrategy.name(),
                    assessment.tier().name(), false, startNanos);
            throw new ClientException("previous_response_id 对应原模型配置已变更，请移除 previous_response_id 重建新会话",
                    LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
        }

        // 自定义组严格核验成员归属；默认 auto 组仅关闭 participate_in_auto=0 且启用健康时按 Smooth Drain 平滑收尾。
        boolean draining = false;
        if (target.explicitMemberIds() != null) {
            if (!target.explicitMemberIds().contains(binding.serviceId())) {
                metricsRecorder.recordResponsesBinding("lookup", "unavailable");
                metricsRecorder.recordDecision("response_chain_unavailable", effectiveStrategy.name(),
                        assessment.tier().name(), false, startNanos);
                throw new ClientException("previous_response_id 对应原模型不在当前自定义路由组中，请改用原路由组或重建新会话",
                        LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
            }
        } else if (!boundEntry.participateInAuto()) {
            draining = true;
        }

        RouteCandidateDescriptor desc = boundEntry.toDescriptor();
        // 强绑定仅锁定单一候选且禁止 failover：跳过无锁软预算提示，避免将预算账本瞬时不可用（应由执行期 begin/permit 抛 503 重试）
        // 误映为 400 A000816 诱导客户端销毁会话链，同时节省热路径 1~2 次冗余 DB 查询。
        CandidateRuntimeSnapshot runtime = snapshotLoader.loadSingleRuntimeSnapshot(
                tenant, desc, requestStartedAt, false);
        TenantPlanEntitlement entitlement = tenant.entitlement();

        // 跳过 participate_in_auto 校验（自定义组成员已在上文校验，默认组 participate_in_auto=0 走 Smooth Drain）。
        HardConstraintFilter.FilterOutcome filterOutcome = hardConstraintFilter.filter(
                List.of(desc), Map.of(binding.serviceId(), runtime), requestProfile, assessment,
                entitlement, properties.getContextWindowSafetyRatio(), false, false);
        if (filterOutcome.qualified().isEmpty()) {
            throwPinnedFilterRejection(
                    filterOutcome, runtime, effectiveStrategy, assessment, requestStartedAt, startNanos);
        }

        MultiObjectiveRouteScorer.ScoringOutcome scoringOutcome = scorer.scoreAndRankWithDetails(
                List.of(desc), Map.of(binding.serviceId(), runtime), profileResolver,
                requestProfile, assessment, effectiveWeights, policy.unpricedModelPolicy(),
                properties.getTelemetry().getMinLatencySamples(), null,
                new MultiObjectiveRouteScorer.StickinessScoringContext(null, 0.0D, 0L, null));
        MultiObjectiveRouteScorer.ScoredCandidate scored = scoringOutcome.ranked().getFirst();
        UpstreamProtocol protocol = desc.protocolFor(ModelOperation.RESPONSES);
        RoutingPlan.PlannedCandidate planned = new RoutingPlan.PlannedCandidate(boundService, protocol, scored);

        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        metricsRecorder.recordResponsesBinding("lookup", draining ? "hit_draining" : "hit");
        metricsRecorder.recordStickiness(SessionIdentity.Source.PREVIOUS_RESPONSE_ID.metricTag(), "hit");
        metricsRecorder.recordDecision(
                "success", effectiveStrategy.name(), assessment.tier().name(), false, startNanos);

        return new RoutingPlan(
                resolved.normalizedAlias(),
                effectiveStrategy,
                effectiveWeights,
                assessment,
                requestProfile,
                policy,
                List.of(planned),
                List.of(),
                latencyMs,
                resolved.sessionId(),
                true,
                true,
                sessionIdentity,
                StickyAnchorState.EMPTY,
                StickyMigrationReason.NONE,
                0.0D,
                0L,
                false);
    }

    /**
     * Responses 请求终态合法（{@code error == null && (status == null || "completed")}）且响应 ID 合规时写入强绑定。
     */
    public void recordBindingIfTerminalValid(Long tenantId,
                                             Long apiKeyId,
                                             LlmServiceDO actualService,
                                             JSONObject responseEnvelope) {
        if (!isEnabled() || tenantId == null || apiKeyId == null || actualService == null || responseEnvelope == null) {
            return;
        }
        if (responseEnvelope.get("error") != null) {
            return;
        }
        String status = responseEnvelope.getString("status");
        if (status != null && !"completed".equals(status)) {
            return;
        }
        Object rawId = responseEnvelope.get("id");
        if (!(rawId instanceof String idText)) {
            return;
        }
        String trimmedId = RequestFeatureExtractor.normalizeNativeSessionKey(idText);
        if (trimmedId == null) {
            return;
        }
        if (!stickinessStore.isAvailable()) {
            return;
        }
        long ttl = properties.getStickiness() == null
                ? DEFAULT_RESPONSES_BINDING_TTL_SECONDS
                : properties.getStickiness().getResponsesBindingTtlSeconds();
        boolean saved = stickinessStore.saveResponsesBinding(
                tenantId, apiKeyId, trimmedId,
                actualService.getServiceId(), actualService.getProvider(), actualService.getModelName(), ttl);
        metricsRecorder.recordResponsesBinding("record", saved ? "saved" : "redis_error");
    }

    /**
     * Responses 强绑定穿透执行遇上游实时 HTTP 404 时，立即清理失效绑定键并打点 {@code upstream_404}。
     */
    public void onUpstream404(UserContext ctx, TenantSnapshot tenant, RoutingPlan plan) {
        if (plan == null || tenant == null || !plan.pinned()
                || !plan.sessionIdentity().isResponsesBinding() || !plan.sessionIdentity().isPresent()
                || ctx == null || ctx.getApiKeyId() == null) {
            return;
        }
        try {
            metricsRecorder.recordResponsesBinding("lookup", "upstream_404");
            stickinessStore.deleteResponsesBinding(tenant.tenantId(), ctx.getApiKeyId(), plan.sessionIdentity().key());
        } catch (RuntimeException e) {
            log.debug("[llm-routing] 清理上游 404 Responses 绑定失败（忽略）: tenantId={}", tenant.tenantId(), e);
        }
    }

    /** 返回平台配置的默认 429 冷却秒数（供同步穿透遇上游实时 429 返回动态 Retry-After）。 */
    public long defaultRateLimitCooldownSeconds() {
        return Math.max(1L, properties.getTelemetry().getRateLimitCooldownSeconds());
    }

    /** 计算当前自然分钟剩余秒数（恒返回 {@code [1, 60]}，用于模型级限流饱和动态 Retry-After）。 */
    public static long currentMinuteRemainingSeconds(Instant now) {
        long epochSec = (now == null ? Instant.now() : now).getEpochSecond();
        long rem = 60L - (epochSec % 60L);
        return rem <= 0L ? 60L : rem;
    }

    private void throwPinnedFilterRejection(HardConstraintFilter.FilterOutcome filterOutcome,
                                            CandidateRuntimeSnapshot runtime,
                                            RouteStrategy effectiveStrategy,
                                            ComplexityAssessment assessment,
                                            Instant requestStartedAt,
                                            long startNanos) {
        if (!filterOutcome.runtimeDegraded().isEmpty()) {
            if (runtime.circuitOpen()) {
                metricsRecorder.recordResponsesBinding("lookup", "unavailable");
                metricsRecorder.recordDecision("response_chain_unavailable", effectiveStrategy.name(),
                        assessment.tier().name(), false, startNanos);
                throw new ClientException("previous_response_id 对应原模型已熔断，请移除 previous_response_id 重建新会话",
                        LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
            }
            if (runtime.cooldownRemainingMs() > 0L) {
                if (runtime.cooldownReason() == CooldownReason.RATE_LIMIT) {
                    long retryAfter = Math.max(1L, (runtime.cooldownRemainingMs() + 999L) / 1_000L);
                    metricsRecorder.recordResponsesBinding("lookup", "rate_limited");
                    metricsRecorder.recordDecision("response_chain_rate_limited", effectiveStrategy.name(),
                            assessment.tier().name(), false, startNanos);
                    throw new RouteRateLimitException(
                            "previous_response_id 对应原模型触发限流冷却，请在 " + retryAfter + " 秒后重试",
                            LlmForwardErrorCodeEnum.RESPONSE_CHAIN_RATE_LIMITED, retryAfter);
                }
                metricsRecorder.recordResponsesBinding("lookup", "unavailable");
                metricsRecorder.recordDecision("response_chain_unavailable", effectiveStrategy.name(),
                        assessment.tier().name(), false, startNanos);
                throw new ClientException(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
            }
            if (runtime.modelRateSaturated()) {
                long retryAfter = currentMinuteRemainingSeconds(requestStartedAt);
                metricsRecorder.recordResponsesBinding("lookup", "rate_limited");
                metricsRecorder.recordDecision("response_chain_rate_limited", effectiveStrategy.name(),
                        assessment.tier().name(), false, startNanos);
                throw new RouteRateLimitException(
                        "previous_response_id 对应原模型本分钟限流配额已满，请在 " + retryAfter + " 秒后重试",
                        LlmForwardErrorCodeEnum.RESPONSE_CHAIN_RATE_LIMITED, retryAfter);
            }
        }
        metricsRecorder.recordResponsesBinding("lookup", "unavailable");
        metricsRecorder.recordDecision("response_chain_unavailable", effectiveStrategy.name(),
                assessment.tier().name(), false, startNanos);
        throw new ClientException(LlmForwardErrorCodeEnum.RESPONSE_CHAIN_MODEL_UNAVAILABLE);
    }

    private boolean matchesBoundConfig(SessionStickinessStore.ResponsesBinding binding, LlmServiceDO service) {
        if (binding.provider() != null && !binding.provider().isBlank()) {
            String boundProvider = binding.provider().trim().toLowerCase(Locale.ROOT);
            String actualProvider = service.getProvider() == null
                    ? "" : service.getProvider().trim().toLowerCase(Locale.ROOT);
            if (!boundProvider.equals(actualProvider)) {
                return false;
            }
        }
        if (binding.modelName() != null && !binding.modelName().isBlank()) {
            String boundModel = binding.modelName().trim();
            String actualModel = service.getModelName() == null ? "" : service.getModelName().trim();
            if (!Objects.equals(boundModel, actualModel)) {
                return false;
            }
        }
        return true;
    }
}
