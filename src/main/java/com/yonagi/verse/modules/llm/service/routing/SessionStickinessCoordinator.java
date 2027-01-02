package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.domain.routing.CandidateRuntimeSnapshot;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.DynamicStickinessPolicy;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.SessionIdentity;
import com.yonagi.verse.modules.llm.domain.routing.StickyAnchorState;
import com.yonagi.verse.modules.llm.domain.routing.StickyMigrationReason;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.routing.SessionStickinessStore;
import com.yonagi.verse.modules.llm.service.UpstreamFailureException;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

/**
 * 多轮软会话粘性全生命周期协调器（覆盖 v2 动态 Prompt Cache 感知模式与 v1 静态回退模式）。
 *
 * <p>集中维护软粘性的全部关键不变量：</p>
 * <ul>
 *     <li>规划前读取：保留墓碑态与升档破粘后的 {@code generation} 供终态 CAS 推进代际；</li>
 *     <li>评分期衔接：高延迟退避与同池健康中位延迟严格在质量门槛预筛后子集内计算；
 *     单轮能力不兼容或未过质量门槛严禁置 {@code stickyAnchorUnhealthy=true}；</li>
 *     <li>终态提交与失效：成功时按自适应慢判定执行单 Key Lua CAS 提交，失败且原锚点不健康时写入保护墓碑；</li>
 *     <li>监控统一：STATIC 与 DYNAMIC 模式统一使用双标签 {@code {source, result}}，杜绝 Prometheus 注册冲突。</li>
 * </ul>
 */
@Slf4j
@Component
public class SessionStickinessCoordinator {

    private static final int STICKINESS_BREAK_TIER_DELTA = 2;

    private final LlmRoutingProperties properties;
    private final DynamicStickinessPolicy dynamicStickinessPolicy;
    private final SessionStickinessStore stickinessStore;
    private final RoutingMetricsRecorder metricsRecorder;

    @Autowired
    public SessionStickinessCoordinator(LlmRoutingProperties properties,
                                        DynamicStickinessPolicy dynamicStickinessPolicy,
                                        SessionStickinessStore stickinessStore,
                                        RoutingMetricsRecorder metricsRecorder) {
        this.properties = properties;
        this.dynamicStickinessPolicy = dynamicStickinessPolicy == null
                ? new DynamicStickinessPolicy() : dynamicStickinessPolicy;
        this.stickinessStore = stickinessStore == null
                ? new SessionStickinessStore(null) : stickinessStore;
        this.metricsRecorder = metricsRecorder;
    }

    /** 向下透传 {@link MeterRegistry} 至底层粘性存储（供单测直接实例化链路使用）。 */
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        if (this.stickinessStore != null) {
            this.stickinessStore.setMeterRegistry(meterRegistry);
        }
    }

    /** 判断当前是否启用 Prompt Cache 感知动态粘性模式（DYNAMIC 为默认，STATIC 为一键回退模式）。 */
    public boolean isDynamicStickinessMode() {
        LlmRoutingProperties.Stickiness cfg = properties.getStickiness();
        return cfg == null || cfg.getMode() == null || cfg.getMode() == LlmRoutingProperties.StickinessMode.DYNAMIC;
    }

    /**
     * 在评分前读取当前请求的软会话粘性锚点（含非法 {@code prompt_cache_key} 打点与复杂度跃升破粘）。
     */
    public StickyLookup lookup(UserContext ctx,
                               Long tenantId,
                               RouteAliasResolver.ResolvedRouteRequest resolved,
                               SessionIdentity sessionIdentity,
                               ComplexityTier currentTier,
                               RoutePolicyConfig policy,
                               boolean shadowReadOnly) {
        boolean dynamicMode = isDynamicStickinessMode();
        if (!shadowReadOnly && dynamicMode && policy.sessionStickinessEnabled()
                && sessionIdentity.isInvalidPromptCacheKey()) {
            metricsRecorder.recordStickiness(SessionIdentity.Source.PROMPT_CACHE_KEY.metricTag(), "invalid_skipped");
        }

        String stickyGroup = resolved.stickyGroupKey();
        boolean softStickyActive = !shadowReadOnly && policy.sessionStickinessEnabled()
                && ctx != null && ctx.getApiKeyId() != null;
        if (!softStickyActive) {
            return StickyLookup.NONE;
        }
        if (dynamicMode) {
            return sessionIdentity.isSoftStickiness()
                    ? lookupDynamicStickiness(tenantId, ctx.getApiKeyId(), stickyGroup, sessionIdentity, currentTier)
                    : StickyLookup.NONE;
        }
        return resolved.sessionId() != null
                ? lookupStaticStickiness(tenantId, ctx.getApiKeyId(), stickyGroup, resolved.sessionId(), currentTier)
                : StickyLookup.NONE;
    }

    /**
     * 在硬过滤与质量门槛预筛之后、多目标加权打分之前，计算动态粘性加分、缓存命中预期、延迟退避后置与锚点健康态。
     */
    public StickyScoringEvaluation evaluateForScoring(StickyLookup stickyLookup,
                                                      HardConstraintFilter.FilterOutcome filterOutcome,
                                                      MultiObjectiveRouteScorer.QualityGateSelection gateSelection,
                                                      Map<Long, CandidateRuntimeSnapshot> runtimeByService,
                                                      RequestProfile requestProfile,
                                                      RouteStrategy effectiveStrategy,
                                                      boolean usingCustomWeights) {
        boolean dynamicMode = isDynamicStickinessMode();
        List<RouteCandidateDescriptor> gatePassedDescriptors = gateSelection.passedDescriptors();

        Long candidateStickyId = stickyLookup == null ? null : stickyLookup.candidateStickyId();
        Long scoringStickyId = candidateStickyId;
        double effectiveBonus = properties.getStickinessBonus();
        Long expectedStickyCachedTokensArg = null;
        Long demoteServiceId = null;
        StickyMigrationReason migrationReason = StickyMigrationReason.NONE;
        double poolHealthyMedianMs = 0.0D;
        long expectedStickyCachedTokens = 0L;
        boolean stickyAnchorUnhealthy = false;

        if (dynamicMode) {
            DynamicStickinessPolicy.Config stickyCfg = properties.toDynamicStickinessConfig();
            if (candidateStickyId != null) {
                boolean stickyInQualified = filterOutcome.qualified().stream()
                        .anyMatch(c -> candidateStickyId.equals(c.serviceId()));
                if (!stickyInQualified) {
                    HardConstraintFilter.RejectedCandidate stickyRejection =
                            findRejection(filterOutcome.rejected(), candidateStickyId);
                    boolean inCooldown = stickyRejection != null && "IN_COOLDOWN".equals(stickyRejection.reason());
                    migrationReason = inCooldown ? StickyMigrationReason.COOLDOWN : StickyMigrationReason.UNAVAILABLE;
                    // 仅当锚点已下线/停用/移出组、退出默认 auto 池或运行态故障时才标记为不可用；单轮请求能力/上下文不兼容不得墓碑健康锚点。
                    stickyAnchorUnhealthy = stickyRejection == null
                            || stickyRejection.runtimeOnly()
                            || "OPTED_OUT_OF_AUTO".equals(stickyRejection.reason());
                    scoringStickyId = null;
                    effectiveBonus = 0.0D;
                    expectedStickyCachedTokensArg = 0L;
                    poolHealthyMedianMs = dynamicStickinessPolicy.computePoolHealthyMedianMs(
                            gatePassedDescriptors, runtimeByService, null,
                            requestProfile.stream(), stickyCfg.minLatencySamples());
                } else if (!gateSelection.containsServiceId(candidateStickyId)) {
                    // 单轮任务未通过质量门槛（BELOW_QUALITY_GATE）：锚点模型本身健康，归类为 UNAVAILABLE 迁出但不置 stickyAnchorUnhealthy。
                    migrationReason = StickyMigrationReason.UNAVAILABLE;
                    stickyAnchorUnhealthy = false;
                    scoringStickyId = null;
                    effectiveBonus = 0.0D;
                    expectedStickyCachedTokensArg = 0L;
                    poolHealthyMedianMs = dynamicStickinessPolicy.computePoolHealthyMedianMs(
                            gatePassedDescriptors, runtimeByService, null,
                            requestProfile.stream(), stickyCfg.minLatencySamples());
                } else {
                    DynamicStickinessPolicy.LatencyBackoffEvaluation backoff =
                            dynamicStickinessPolicy.evaluateLatencyBackoff(
                                    candidateStickyId, stickyLookup.anchor(), gatePassedDescriptors,
                                    runtimeByService, requestProfile.stream(), stickyCfg);
                    poolHealthyMedianMs = backoff.peerHealthyMedianMs();
                    if (backoff.triggered()) {
                        migrationReason = backoff.reason();
                        demoteServiceId = candidateStickyId;
                        scoringStickyId = null;
                        effectiveBonus = 0.0D;
                        expectedStickyCachedTokensArg = 0L;
                    } else {
                        CandidateRuntimeSnapshot stickyRuntime = runtimeByService.get(candidateStickyId);
                        DynamicStickinessPolicy.StickinessValuation valuation =
                                dynamicStickinessPolicy.evaluateBonusAndCache(
                                        requestProfile,
                                        stickyRuntime == null ? null : stickyRuntime.pricingSnapshot(),
                                        effectiveStrategy,
                                        usingCustomWeights,
                                        stickyCfg);
                        effectiveBonus = valuation.dynamicBonus();
                        expectedStickyCachedTokens = valuation.expectedCachedTokens();
                        expectedStickyCachedTokensArg = expectedStickyCachedTokens;
                    }
                }
            } else {
                poolHealthyMedianMs = dynamicStickinessPolicy.computePoolHealthyMedianMs(
                        gatePassedDescriptors, runtimeByService, null,
                        requestProfile.stream(), stickyCfg.minLatencySamples());
            }
        }

        MultiObjectiveRouteScorer.StickinessScoringContext scoringContext =
                new MultiObjectiveRouteScorer.StickinessScoringContext(
                        scoringStickyId, effectiveBonus, expectedStickyCachedTokensArg, demoteServiceId);
        return new StickyScoringEvaluation(
                scoringContext,
                migrationReason,
                poolHealthyMedianMs,
                expectedStickyCachedTokens,
                stickyAnchorUnhealthy);
    }

    /**
     * 判定本次路由首选候选是否命中会话粘性，并统一记录双标签 {@code verse.llm.routing.stickiness} 指标。
     */
    public boolean recordPlanOutcome(UserContext ctx,
                                     RoutePolicyConfig policy,
                                     boolean shadowReadOnly,
                                     RouteAliasResolver.ResolvedRouteRequest resolved,
                                     SessionIdentity sessionIdentity,
                                     StickyLookup stickyLookup,
                                     StickyMigrationReason migrationReason,
                                     Long topServiceId) {
        boolean stickyHit = stickyLookup.candidateStickyId() != null
                && !migrationReason.isLatencyBackoff()
                && stickyLookup.candidateStickyId().equals(topServiceId);

        boolean softStickyActive = !shadowReadOnly && policy.sessionStickinessEnabled()
                && ctx != null && ctx.getApiKeyId() != null;
        if (softStickyActive) {
            if (isDynamicStickinessMode() && sessionIdentity.isSoftStickiness()) {
                String stickyOutcome = classifyDynamicStickinessResult(stickyLookup, migrationReason, stickyHit);
                metricsRecorder.recordStickiness(sessionIdentity.metricSourceTag(), stickyOutcome);
            } else if (!isDynamicStickinessMode() && resolved.sessionId() != null) {
                String stickyOutcome = stickyLookup.brokenByEscalation() ? "broken_escalation"
                        : stickyLookup.candidateStickyId() == null ? "miss"
                        : stickyHit ? "hit" : "broken_unavailable";
                // STATIC 模式与 DYNAMIC 模式统一使用双标签，彻底杜绝 Prometheus 标签数冲突。
                metricsRecorder.recordStickiness(SessionIdentity.Source.HEADER_SESSION_ID.metricTag(), stickyOutcome);
            }
        }
        return stickyHit;
    }

    /**
     * 刷新多轮会话粘性映射（v1 STATIC 兼容入口；DYNAMIC 模式统一经由 {@link #onExecutionSuccess} 原子提交）。
     */
    public void recordStaticStickiness(Long tenantId,
                                       Long apiKeyId,
                                       String sessionId,
                                       Long serviceId,
                                       ComplexityTier tier,
                                       RoutePolicyConfig policy) {
        if (tenantId == null || apiKeyId == null || sessionId == null
                || serviceId == null || tier == null || policy == null || !policy.sessionStickinessEnabled()) {
            return;
        }
        stickinessStore.writeStaticAnchor(
                tenantId, apiKeyId, stickyGroupSegment(policy.routeAlias()),
                sessionId, serviceId, tier.level(), policy.stickinessTtlSeconds());
    }

    /**
     * 终态成功软粘性处理：汇总 Prompt Cache Token 遥测，并在非强绑定且开启软粘性时按模式提交 v2 Lua CAS 或 v1 静态锚点。
     */
    public void onExecutionSuccess(UserContext ctx,
                                   TenantSnapshot tenant,
                                   RoutingPlan plan,
                                   LlmServiceDO actualService,
                                   long ttftMs,
                                   long e2eMs,
                                   UsageBreakdown normalizedUsage) {
        boolean actualStickyHit = plan.stickyHit() && !plan.candidates().isEmpty()
                && actualService.getServiceId().equals(plan.candidates().getFirst().service().getServiceId());
        metricsRecorder.recordCacheTokenTelemetry(actualStickyHit, normalizedUsage);

        if (plan.pinned() || !plan.policy().sessionStickinessEnabled()
                || ctx == null || ctx.getApiKeyId() == null) {
            return;
        }

        if (!isDynamicStickinessMode()) {
            recordStaticStickiness(tenant.tenantId(), ctx.getApiKeyId(), plan.sessionId(),
                    actualService.getServiceId(), plan.assessment().tier(), plan.policy());
            return;
        }

        SessionIdentity identity = plan.sessionIdentity();
        if (!identity.isSoftStickiness()) {
            return;
        }

        StickyAnchorState anchor = plan.stickyAnchor();
        boolean hitOriginalAnchor = anchor.hasActiveAnchor()
                && actualService.getServiceId().equals(anchor.serviceId());
        long expectedCached = hitOriginalAnchor ? plan.expectedStickyCachedTokens() : 0L;
        Long actualOutputTokens = normalizedUsage == null ? null : normalizedUsage.outputTokens();
        boolean slow = dynamicStickinessPolicy.isSlowResponse(
                plan.requestProfile().stream(),
                ttftMs,
                e2eMs,
                plan.requestProfile().estimatedInputTokens(),
                expectedCached,
                actualOutputTokens,
                plan.assessment().tier(),
                plan.poolHealthyMedianLatencyMs(),
                properties.toDynamicStickinessConfig());

        String groupSegment = stickyGroupSegment(plan.policy().routeAlias());
        SessionStickinessStore.AnchorWriteOutcome writeOutcome = stickinessStore.commitDynamicAnchor(
                tenant.tenantId(),
                ctx.getApiKeyId(),
                groupSegment,
                identity,
                anchor.generation(),
                anchor.expectedServiceIdOrZero(),
                actualService.getServiceId(),
                plan.assessment().tier().level(),
                slow,
                plan.policy().stickinessTtlSeconds());
        if (writeOutcome.metricTag() != null) {
            metricsRecorder.recordAnchorWrite(identity.metricSourceTag(), writeOutcome.metricTag());
        }

        // 仅当本次规划触发了迁移且最终实际成功模型 != 原粘性模型时记为成功迁移（回落原模型 A 不计迁移成功）。
        if (plan.migrationReason() != StickyMigrationReason.NONE
                && anchor.hasActiveAnchor()
                && !actualService.getServiceId().equals(anchor.serviceId())) {
            metricsRecorder.recordMigration(identity.metricSourceTag(), plan.migrationReason().metricTag(), "success");
        }
    }

    /**
     * 终态失败软粘性处理：在 DYNAMIC 模式下记录迁移失败并在原粘性模型不健康时 CAS 写入墓碑失效原锚点。
     */
    public void onExecutionFailure(UserContext ctx,
                                   TenantSnapshot tenant,
                                   RoutingPlan plan,
                                   boolean stickyAnchorUnhealthy) {
        if (plan == null || tenant == null || plan.pinned()
                || !isDynamicStickinessMode() || !plan.policy().sessionStickinessEnabled()
                || ctx == null || ctx.getApiKeyId() == null) {
            return;
        }
        SessionIdentity identity = plan.sessionIdentity();
        if (!identity.isSoftStickiness()) {
            return;
        }
        try {
            StickyAnchorState anchor = plan.stickyAnchor();
            if (plan.migrationReason() != StickyMigrationReason.NONE && anchor.hasActiveAnchor()) {
                metricsRecorder.recordMigration(
                        identity.metricSourceTag(), plan.migrationReason().metricTag(), "failed");
            }
            if (stickyAnchorUnhealthy && anchor.hasActiveAnchor()) {
                String groupSegment = stickyGroupSegment(plan.policy().routeAlias());
                SessionStickinessStore.AnchorWriteOutcome outcome = stickinessStore.invalidateDynamicAnchor(
                        tenant.tenantId(),
                        ctx.getApiKeyId(),
                        groupSegment,
                        identity,
                        anchor.generation(),
                        anchor.serviceId(),
                        plan.policy().stickinessTtlSeconds());
                if (outcome.metricTag() != null) {
                    metricsRecorder.recordAnchorWrite(identity.metricSourceTag(), outcome.metricTag());
                }
            }
        } catch (RuntimeException e) {
            log.debug("[llm-routing] 终态失败锚点失效回调异常（忽略以保护失败归因）: tenantId={}", tenant.tenantId(), e);
        }
    }

    /**
     * 判断执行期异常是否属于应触发原粘性锚点墓碑失效的健康/鉴权/限流异常。
     *
     * <p>客户端 400/404/422 参数错不失效锚点；401/403/408/429/5xx、超时与上游健康异常均触发墓碑失效。</p>
     */
    public static boolean isAnchorInvalidatingFailure(Throwable error) {
        if (error == null) {
            return false;
        }
        if (error instanceof TimeoutException) {
            return true;
        }
        if (error instanceof UpstreamFailureException ufe) {
            Integer status = ufe.getUpstreamStatus();
            if (status != null) {
                if (status == 401 || status == 403 || status == 408 || status == 429 || status >= 500) {
                    return true;
                }
                if (status >= 400 && status < 500) {
                    return false;
                }
            }
            return ufe.isUpstreamHealthFailure();
        }
        return false;
    }

    static String stickyGroupSegment(String routeAlias) {
        String normalized = RoutePolicyResolver.normalizeStoredAlias(routeAlias);
        if (normalized == null || RouteAliasResolver.AUTO_ALIAS.equals(normalized)) {
            return "default";
        }
        return normalized.startsWith(RouteAliasResolver.AUTO_PREFIX)
                ? normalized.substring(RouteAliasResolver.AUTO_PREFIX.length())
                : normalized;
    }

    private StickyLookup lookupDynamicStickiness(Long tenantId, Long apiKeyId, String groupSegment,
                                                 SessionIdentity identity, ComplexityTier currentTier) {
        StickyAnchorState anchor = stickinessStore.readDynamicAnchor(tenantId, apiKeyId, groupSegment, identity);
        if (!anchor.hasActiveAnchor()) {
            // 即使读取到 TOMBSTONE(sid=0, gen=g)，也必须保留 anchor.generation() 传入 RoutingPlan。
            return new StickyLookup(null, false, anchor);
        }
        int prevLevel = anchor.tierLevel() > 0 ? anchor.tierLevel() : currentTier.level();
        if (currentTier.level() - prevLevel >= STICKINESS_BREAK_TIER_DELTA) {
            // 复杂度跃升 >= 2 档时打破本次粘性，但保留原 anchor（含 expectedGen）供成功后 CAS 迁移推进代际。
            return new StickyLookup(null, true, anchor);
        }
        return new StickyLookup(anchor.serviceId(), false, anchor);
    }

    private StickyLookup lookupStaticStickiness(Long tenantId, Long apiKeyId, String groupSegment,
                                                String sessionId, ComplexityTier currentTier) {
        Optional<SessionStickinessStore.StaticAnchor> anchorOpt =
                stickinessStore.readStaticAnchor(tenantId, apiKeyId, groupSegment, sessionId);
        if (anchorOpt.isEmpty()) {
            return StickyLookup.NONE;
        }
        SessionStickinessStore.StaticAnchor anchor = anchorOpt.get();
        int prevLevel = anchor.tierLevel() > 0 ? anchor.tierLevel() : currentTier.level();
        if (currentTier.level() - prevLevel >= STICKINESS_BREAK_TIER_DELTA) {
            return new StickyLookup(null, true, StickyAnchorState.EMPTY);
        }
        return new StickyLookup(anchor.serviceId(), false, StickyAnchorState.EMPTY);
    }

    private String classifyDynamicStickinessResult(StickyLookup lookup,
                                                   StickyMigrationReason migrationReason,
                                                   boolean stickyHit) {
        if (lookup.brokenByEscalation()) {
            return "broken_escalation";
        }
        if (lookup.candidateStickyId() == null) {
            return "miss";
        }
        if (migrationReason != StickyMigrationReason.NONE) {
            return migrationReason.stickinessResultTag();
        }
        return stickyHit ? "hit" : "outscored";
    }

    private static HardConstraintFilter.RejectedCandidate findRejection(
            List<HardConstraintFilter.RejectedCandidate> rejected, Long serviceId) {
        if (rejected == null || serviceId == null) {
            return null;
        }
        for (HardConstraintFilter.RejectedCandidate item : rejected) {
            if (serviceId.equals(item.serviceId())) {
                return item;
            }
        }
        return null;
    }

    /** 软粘性规划前查找快照。 */
    public record StickyLookup(
            /** 本次请求允许参与评分加分的粘性候选服务 ID（未命中或已破粘为空）。 */
            Long candidateStickyId,
            /** 是否因复杂度跃升 >= 2 档主动破粘。 */
            boolean brokenByEscalation,
            /** 读取到的 v2 软粘性锚点快照（保留代际供终态 CAS 使用）。 */
            StickyAnchorState anchor
    ) {
        /** 无软粘性锚点常量。 */
        public static final StickyLookup NONE = new StickyLookup(null, false, StickyAnchorState.EMPTY);
    }

    /** 软粘性评分期评估结果（传入多目标评分器并透传至 {@link RoutingPlan}）。 */
    public record StickyScoringEvaluation(
            /** 传递给多目标评分器的粘性加分、缓存预期与退避后置上下文。 */
            MultiObjectiveRouteScorer.StickinessScoringContext scoringContext,
            /** 软粘性主动迁出原因（未迁移为 {@link StickyMigrationReason#NONE}）。 */
            StickyMigrationReason migrationReason,
            /** 同池健康达标候选中位延迟（毫秒；无样本为 0）。 */
            double poolHealthyMedianLatencyMs,
            /** 预期命中 Prompt Cache 的 Token 数（无预期为 0）。 */
            long expectedStickyCachedTokens,
            /** 原粘性锚点自身是否不可用或已退出路由池（单轮能力/质量不兼容恒为 false）。 */
            boolean stickyAnchorUnhealthy
    ) {
    }
}
