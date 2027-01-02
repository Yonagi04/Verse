package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.modules.llm.api.RouteResponseHeaders;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestProfile;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.RouteWeights;
import com.yonagi.verse.modules.llm.domain.routing.SessionIdentity;
import com.yonagi.verse.modules.llm.domain.routing.StickyAnchorState;
import com.yonagi.verse.modules.llm.domain.routing.StickyMigrationReason;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;

import java.util.List;

/**
 * 一次智能路由决策的不可变执行计划。
 */
public record RoutingPlan(
        /** 原始请求保留别名（如 {@code auto} / {@code auto:cost}）。 */
        String requestedModel,
        /** 生效优化策略。 */
        RouteStrategy effectiveStrategy,
        /** 生效四维权重。 */
        RouteWeights effectiveWeights,
        /** 复杂度与领域评估结果。 */
        ComplexityAssessment assessment,
        /** 请求特征快照。 */
        RequestProfile requestProfile,
        /** 租户生效路由策略配置。 */
        RoutePolicyConfig policy,
        /** 按综合得分排序的有序候选执行队列（{@code pinned=true} 时长度恒 {@code <= 1}）。 */
        List<PlannedCandidate> candidates,
        /** 被硬约束或运行态过滤淘汰的候选明细。 */
        List<HardConstraintFilter.RejectedCandidate> rejected,
        /** 路由决策总耗时（毫秒）。 */
        long routeLatencyMs,
        /** 本次请求显式头会话粘性标识（可空，兼容既有契约）。 */
        String sessionId,
        /** 首选候选是否命中会话粘性或响应链强绑定。 */
        boolean stickyHit,
        /** 是否为 Responses {@code previous_response_id} 强绑定计划（严禁跨模型故障切换）。 */
        boolean pinned,
        /** 归一化后的请求会话标识与来源。 */
        SessionIdentity sessionIdentity,
        /** 路由规划阶段读取的 v2 软粘性锚点快照（保留代际供终态 CAS 提交或墓碑失效）。 */
        StickyAnchorState stickyAnchor,
        /** 软粘性主动破粘/迁出原因（未触发迁移为 {@link StickyMigrationReason#NONE}）。 */
        StickyMigrationReason migrationReason,
        /** 同池健康达标候选中位延迟（毫秒，供响应后自适应慢判定使用；无样本为 0）。 */
        double poolHealthyMedianLatencyMs,
        /** 粘性候选预期缓存命中 Token 数（供响应后冷预填充自适应慢判定扣除；未命中为 0）。 */
        long expectedStickyCachedTokens,
        /** 路由规划阶段是否已确认原粘性锚点自身不可用或已退出路由池（不含单轮请求能力/质量不兼容）。 */
        boolean stickyAnchorUnhealthy
) {

    public RoutingPlan {
        if (sessionIdentity == null) {
            sessionIdentity = SessionIdentity.NONE;
        }
        if (stickyAnchor == null) {
            stickyAnchor = StickyAnchorState.EMPTY;
        }
        if (migrationReason == null) {
            migrationReason = StickyMigrationReason.NONE;
        }
        if (!Double.isFinite(poolHealthyMedianLatencyMs) || poolHealthyMedianLatencyMs < 0.0D) {
            poolHealthyMedianLatencyMs = 0.0D;
        }
        if (expectedStickyCachedTokens < 0L) {
            expectedStickyCachedTokens = 0L;
        }
    }

    /** 兼容 17 参构造器（按锚点存在且迁移原因为 COOLDOWN/UNAVAILABLE 推导锚点不可用状态）。 */
    public RoutingPlan(String requestedModel,
                       RouteStrategy effectiveStrategy,
                       RouteWeights effectiveWeights,
                       ComplexityAssessment assessment,
                       RequestProfile requestProfile,
                       RoutePolicyConfig policy,
                       List<PlannedCandidate> candidates,
                       List<HardConstraintFilter.RejectedCandidate> rejected,
                       long routeLatencyMs,
                       String sessionId,
                       boolean stickyHit,
                       boolean pinned,
                       SessionIdentity sessionIdentity,
                       StickyAnchorState stickyAnchor,
                       StickyMigrationReason migrationReason,
                       double poolHealthyMedianLatencyMs,
                       long expectedStickyCachedTokens) {
        this(requestedModel, effectiveStrategy, effectiveWeights, assessment, requestProfile, policy,
                candidates, rejected, routeLatencyMs, sessionId, stickyHit, pinned,
                sessionIdentity, stickyAnchor, migrationReason, poolHealthyMedianLatencyMs, expectedStickyCachedTokens,
                stickyAnchor != null && stickyAnchor.hasActiveAnchor()
                        && (migrationReason == StickyMigrationReason.COOLDOWN
                        || migrationReason == StickyMigrationReason.UNAVAILABLE));
    }

    /** 兼容既有 11 参构造器（默认非强绑定、无动态锚点状态）。 */
    public RoutingPlan(String requestedModel,
                       RouteStrategy effectiveStrategy,
                       RouteWeights effectiveWeights,
                       ComplexityAssessment assessment,
                       RequestProfile requestProfile,
                       RoutePolicyConfig policy,
                       List<PlannedCandidate> candidates,
                       List<HardConstraintFilter.RejectedCandidate> rejected,
                       long routeLatencyMs,
                       String sessionId,
                       boolean stickyHit) {
        this(requestedModel, effectiveStrategy, effectiveWeights, assessment, requestProfile, policy,
                candidates, rejected, routeLatencyMs, sessionId, stickyHit,
                false,
                (sessionId != null && !sessionId.isBlank())
                        ? new SessionIdentity(SessionIdentity.Source.HEADER_SESSION_ID, sessionId, false)
                        : SessionIdentity.NONE,
                StickyAnchorState.EMPTY,
                StickyMigrationReason.NONE,
                0.0D,
                0L,
                false);
    }

    /**
     * 显式屏蔽原始 {@code sessionId} 及候选实体敏感字段，防止日志或异常堆栈泄露会话键与模型凭证（INV-06）。
     */
    @Override
    public String toString() {
        return "RoutingPlan["
                + "requestedModel=" + requestedModel
                + ", effectiveStrategy=" + effectiveStrategy
                + ", complexityTier=" + (assessment == null ? null : assessment.tier())
                + ", candidateCount=" + (candidates == null ? 0 : candidates.size())
                + ", rejectedCount=" + (rejected == null ? 0 : rejected.size())
                + ", routeLatencyMs=" + routeLatencyMs
                + ", hasSessionId=" + (sessionId != null && !sessionId.isBlank())
                + ", stickyHit=" + stickyHit
                + ", pinned=" + pinned
                + ", sessionIdentity=" + sessionIdentity
                + ", migrationReason=" + migrationReason
                + ", stickyAnchorUnhealthy=" + stickyAnchorUnhealthy
                + ']';
    }

    /**
     * 针对实际执行命中的候选与尝试序号构建精确的 HTTP 响应头元数据。
     *
     * @param actual       实际完成执行的候选
     * @param attemptIndex 命中序号（从 1 开始）
     * @return 路由响应头快照
     */
    public RouteResponseHeaders headersFor(PlannedCandidate actual, int attemptIndex) {
        return new RouteResponseHeaders(
                requestedModel,
                actual.service().getName(),
                effectiveStrategy.name(),
                assessment.tier().name(),
                routeLatencyMs,
                attemptIndex);
    }

    /** 有序执行队列中的单个候选条目（绑定实体、协议与可解释打分明细）。 */
    public record PlannedCandidate(
            /** LLM 服务配置实体（含密文凭证）。 */
            LlmServiceDO service,
            /** 本次操作生效的上游协议。 */
            UpstreamProtocol protocol,
            /** 完整评分明细。 */
            MultiObjectiveRouteScorer.ScoredCandidate scored
    ) {
        /** 显式屏蔽 {@link LlmServiceDO} 凭证与配置全量字段，仅输出低敏路由摘要。 */
        @Override
        public String toString() {
            return "PlannedCandidate["
                    + "serviceId=" + (service == null ? null : service.getServiceId())
                    + ", modelAlias=" + (service == null ? null : service.getName())
                    + ", protocol=" + protocol
                    + ", totalScore=" + (scored == null ? null : scored.totalScore())
                    + ']';
        }
    }
}
