package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.RouteWeights;
import com.yonagi.verse.modules.llm.domain.routing.StickyMigrationReason;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 多候选路由池评估流水线组件。
 *
 * <p>编排五阶段核心评估链路：加载池与运行态快照 → 硬约束与运行态过滤 → 质量门槛预筛 →
 * 动态粘性评分衔接（延迟退避/缓存红利） → 四维归一化加权评分与排序，并统一提供影子对比同口径成本估算。</p>
 */
@Component
@RequiredArgsConstructor
public class RouteCandidatePoolEvaluator {

    private final LlmRoutingProperties properties;
    private final RouteCandidateSnapshotLoader snapshotLoader;
    private final HardConstraintFilter hardConstraintFilter;
    private final ModelCapabilityProfileResolver profileResolver;
    private final MultiObjectiveRouteScorer scorer;
    private final SessionStickinessCoordinator stickinessCoordinator;

    /**
     * 对目标路由组执行完整候选池过滤、质量门槛、粘性衔接与多目标评分排序。
     */
    public PoolEvaluationResult evaluate(PoolEvaluationRequest req) {
        RouteCandidateSnapshotLoader.PoolSnapshot poolSnapshot = snapshotLoader.loadPoolSnapshot(
                req.tenant(), req.explicitMemberIds(), req.requestStartedAt(), req.shadowReadOnly());
        if (poolSnapshot.isEmpty()) {
            return PoolEvaluationResult.empty();
        }

        boolean isCustomPool = req.explicitMemberIds() != null;
        // 自定义组显式池跳过全局 participate_in_auto 检查（允许旗舰模型退出默认池但加入专属编码组）。
        HardConstraintFilter.FilterOutcome filterOutcome = hardConstraintFilter.filter(
                poolSnapshot.descriptors(),
                poolSnapshot.runtimeByService(),
                req.requestProfile(),
                req.assessment(),
                req.tenant().entitlement(),
                properties.getContextWindowSafetyRatio(),
                req.ignoreApiMaxOutputLimit(),
                !isCustomPool);
        if (filterOutcome.qualified().isEmpty()) {
            return new PoolEvaluationResult(List.of(), filterOutcome, StickyMigrationReason.NONE, 0.0D, 0L, false);
        }

        // 先执行无粘性依赖的质量门槛预筛，确保动态粘性中位延迟与高延迟退避仅在同档达标子集内计算（防混编池 L1 拉低中位触发乒乓抖动）。
        MultiObjectiveRouteScorer.QualityGateSelection gateSelection = scorer.selectQualityGate(
                filterOutcome.qualified(),
                poolSnapshot.runtimeByService(),
                profileResolver,
                req.requestProfile(),
                req.assessment(),
                req.policy().minQualityTier());

        SessionStickinessCoordinator.StickyScoringEvaluation stickyEval =
                stickinessCoordinator.evaluateForScoring(
                        req.stickyLookup(),
                        filterOutcome,
                        gateSelection,
                        poolSnapshot.runtimeByService(),
                        req.requestProfile(),
                        req.effectiveStrategy(),
                        req.usingCustomWeights());

        MultiObjectiveRouteScorer.ScoringOutcome scoringOutcome = scorer.scoreGatePassed(
                gateSelection,
                req.requestProfile(),
                req.assessment(),
                req.effectiveWeights(),
                req.policy().unpricedModelPolicy(),
                properties.getTelemetry().getMinLatencySamples(),
                stickyEval.scoringContext());

        List<MultiObjectiveRouteScorer.ScoredCandidate> ranked = scoringOutcome.ranked();
        List<RoutingPlan.PlannedCandidate> planned = new ArrayList<>(ranked.size());
        for (MultiObjectiveRouteScorer.ScoredCandidate item : ranked) {
            RouteCandidateCacheReader.CachedCandidateEntry raw =
                    poolSnapshot.entryById().get(item.candidate().serviceId());
            if (raw == null) {
                continue;
            }
            UpstreamProtocol protocol = item.candidate().protocolFor(req.requestProfile().operation());
            planned.add(new RoutingPlan.PlannedCandidate(raw.service(), protocol, item));
        }

        List<HardConstraintFilter.RejectedCandidate> allRejected = filterOutcome.rejected();
        if (!scoringOutcome.gateRejected().isEmpty()) {
            List<HardConstraintFilter.RejectedCandidate> merged = new ArrayList<>(
                    filterOutcome.rejected().size() + scoringOutcome.gateRejected().size());
            merged.addAll(filterOutcome.rejected());
            merged.addAll(scoringOutcome.gateRejected());
            allRejected = List.copyOf(merged);
        }

        return new PoolEvaluationResult(
                List.copyOf(planned),
                new HardConstraintFilter.FilterOutcome(
                        filterOutcome.qualified(), filterOutcome.runtimeDegraded(), allRejected),
                stickyEval.migrationReason(),
                stickyEval.poolHealthyMedianLatencyMs(),
                stickyEval.expectedStickyCachedTokens(),
                stickyEval.stickyAnchorUnhealthy());
    }

    /** 按与多目标评分器一致的口径估算指定模型在给定请求下的单次费用（CNY 分；未定价返回 null）。 */
    public Double estimateModelCostFen(Long tenantId,
                                       Long serviceId,
                                       RequestProfile requestProfile,
                                       ComplexityTier tier,
                                       Instant requestStartedAt) {
        PricingSnapshot pricing = snapshotLoader.resolvePricingSnapshot(tenantId, serviceId, requestStartedAt);
        return scorer.estimateCostFen(pricing, requestProfile, tier, false);
    }

    /** 查询租户实时可调用且满足允许文本协议的服务摘要（供 OpenAI {@code /models} 别名暴露判定）。 */
    public RouteCandidateSnapshotLoader.RoutableTextSummary resolveRoutableTextSummary(
            Long tenantId, TenantPlanEntitlement entitlement) {
        return snapshotLoader.resolveRoutableTextSummary(tenantId, entitlement);
    }

    /** 多候选评估流水线输入上下文。 */
    public record PoolEvaluationRequest(
            /** 当前活跃租户快照。 */
            TenantSnapshot tenant,
            /** 提取后的请求特征快照。 */
            RequestProfile requestProfile,
            /** 复杂度与领域评估结果。 */
            ComplexityAssessment assessment,
            /** 生效目标路由组策略配置。 */
            RoutePolicyConfig policy,
            /** 生效优化策略。 */
            RouteStrategy effectiveStrategy,
            /** 生效四维权重。 */
            RouteWeights effectiveWeights,
            /** 是否生效租户自定义四维权重。 */
            boolean usingCustomWeights,
            /** 自定义路由组显式成员 ID 集合（默认 auto 组为空）。 */
            Set<Long> explicitMemberIds,
            /** 规划前软粘性锚点查找结果。 */
            SessionStickinessCoordinator.StickyLookup stickyLookup,
            /** 请求发起时刻（用于分时定价）。 */
            Instant requestStartedAt,
            /** 是否为影子只读模式。 */
            boolean shadowReadOnly,
            /** 是否跳过普通 API {@code max_output_tokens} 硬过滤（PlayGround 工作台为 true）。 */
            boolean ignoreApiMaxOutputLimit
    ) {
    }

    /** 多候选评估流水线输出结果。 */
    public record PoolEvaluationResult(
            /** 按综合得分降序排列的有序可执行候选列表。 */
            List<RoutingPlan.PlannedCandidate> candidates,
            /** 合并硬约束、运行态与质量门槛淘汰明细的完整过滤结果。 */
            HardConstraintFilter.FilterOutcome filterOutcome,
            /** 软粘性主动迁出原因。 */
            StickyMigrationReason migrationReason,
            /** 同池健康达标候选中位延迟（毫秒；无样本为 0）。 */
            double poolHealthyMedianLatencyMs,
            /** 粘性候选预期命中缓存 Token 数。 */
            long expectedStickyCachedTokens,
            /** 原粘性锚点自身是否不可用或已退出路由池。 */
            boolean stickyAnchorUnhealthy
    ) {
        private static final PoolEvaluationResult EMPTY = new PoolEvaluationResult(
                List.of(),
                new HardConstraintFilter.FilterOutcome(List.of(), List.of(), List.of()),
                StickyMigrationReason.NONE,
                0.0D,
                0L,
                false);

        /** 返回空评估结果。 */
        public static PoolEvaluationResult empty() {
            return EMPTY;
        }
    }
}
