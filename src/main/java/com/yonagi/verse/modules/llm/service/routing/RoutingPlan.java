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
        /** 按综合得分排序的有序候选执行队列。 */
        List<PlannedCandidate> candidates,
        /** 被硬约束或运行态过滤淘汰的候选明细。 */
        List<HardConstraintFilter.RejectedCandidate> rejected,
        /** 路由决策总耗时（毫秒）。 */
        long routeLatencyMs,
        /** 本次请求会话粘性标识（可空）。 */
        String sessionId,
        /** 首选候选是否命中会话粘性。 */
        boolean stickyHit
) {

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
    }
}
