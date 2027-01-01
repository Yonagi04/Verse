package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.LlmPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 智能路由硬约束过滤器：在评分前零妥协剔除不合规或不可用模型，并区分能力不匹配与运行态不可用。
 */
@Component
public class HardConstraintFilter {

    /** 默认上下文窗口安全比例（92%）。 */
    private static final double DEFAULT_CONTEXT_SAFETY_RATIO = 0.92D;

    /** 静态淘汰原因码：上下文窗口不足。 */
    public static final String REASON_CONTEXT_WINDOW_INSUFFICIENT = "CONTEXT_WINDOW_INSUFFICIENT";

    /**
     * 对候选模型集合执行硬约束与运行态过滤。
     *
     * @param candidates          已确认租户内可调用的候选静态视图列表
     * @param runtimeByServiceId  各候选的实时运行态快照（可缺失，缺失按健康默认处理）
     * @param profile             请求特征快照
     * @param assessment          复杂度评估（用于估算输出占用的上下文余量）
     * @param entitlement         租户生效套餐权益
     * @param contextSafetyRatio  上下文安全比例（0.5~1.0）
     * @return 过滤结果（包含通过候选、能力合规但运行态降级候选及每条淘汰原因）
     */
    public FilterOutcome filter(List<RouteCandidateDescriptor> candidates,
                                Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                RequestProfile profile,
                                ComplexityAssessment assessment,
                                TenantPlanEntitlement entitlement,
                                double contextSafetyRatio) {
        return filter(candidates, runtimeByServiceId, profile, assessment, entitlement, contextSafetyRatio, false);
    }

    /**
     * 对候选模型集合执行硬约束与运行态过滤（PlayGround 路径可跳过普通 API {@code max_output_tokens} 校验，
     * 由工作台独立参数能力规则 {@code PlaygroundModelParameterPolicy} 负责校验）。
     */
    public FilterOutcome filter(List<RouteCandidateDescriptor> candidates,
                                Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                RequestProfile profile,
                                ComplexityAssessment assessment,
                                TenantPlanEntitlement entitlement,
                                double contextSafetyRatio,
                                boolean ignoreApiMaxOutputLimit) {
        return filter(candidates, runtimeByServiceId, profile, assessment,
                entitlement, contextSafetyRatio, ignoreApiMaxOutputLimit, true);
    }

    /**
     * 对候选模型集合执行硬约束与运行态过滤。
     *
     * @param checkParticipateInAuto {@code true} 时检查全局 {@code participate_in_auto}（默认 {@code auto} 组）；
     *                               {@code false} 时跳过全局开关检查（自定义命名路由组显式候选池）
     */
    public FilterOutcome filter(List<RouteCandidateDescriptor> candidates,
                                Map<Long, CandidateRuntimeSnapshot> runtimeByServiceId,
                                RequestProfile profile,
                                ComplexityAssessment assessment,
                                TenantPlanEntitlement entitlement,
                                double contextSafetyRatio,
                                boolean ignoreApiMaxOutputLimit,
                                boolean checkParticipateInAuto) {
        double safeRatio = contextSafetyRatio > 0.5D && contextSafetyRatio <= 1.0D
                ? contextSafetyRatio : DEFAULT_CONTEXT_SAFETY_RATIO;
        List<RouteCandidateDescriptor> qualified = new ArrayList<>();
        List<RouteCandidateDescriptor> runtimeDegraded = new ArrayList<>();
        List<RejectedCandidate> rejected = new ArrayList<>();

        long outputReserve = profile.requestedMaxOutputTokens() != null
                ? profile.requestedMaxOutputTokens()
                : assessment.tier().estimatedOutputTokens();

        for (RouteCandidateDescriptor candidate : candidates) {
            String staticReason = checkStaticConstraints(
                    candidate, profile, entitlement, outputReserve, safeRatio,
                    ignoreApiMaxOutputLimit, checkParticipateInAuto);
            if (staticReason != null) {
                rejected.add(new RejectedCandidate(candidate.serviceId(), candidate.name(), staticReason, false));
                continue;
            }
            CandidateRuntimeSnapshot runtime = runtimeByServiceId == null
                    ? null : runtimeByServiceId.get(candidate.serviceId());
            String runtimeReason = checkRuntimeAvailability(runtime);
            if (runtimeReason != null) {
                runtimeDegraded.add(candidate);
                rejected.add(new RejectedCandidate(candidate.serviceId(), candidate.name(), runtimeReason, true));
                continue;
            }
            qualified.add(candidate);
        }
        return new FilterOutcome(
                List.copyOf(qualified),
                List.copyOf(runtimeDegraded),
                List.copyOf(rejected));
    }

    private String checkStaticConstraints(RouteCandidateDescriptor candidate,
                                          RequestProfile profile,
                                          TenantPlanEntitlement entitlement,
                                          long outputReserve,
                                          double safeRatio,
                                          boolean ignoreApiMaxOutputLimit,
                                          boolean checkParticipateInAuto) {
        if (checkParticipateInAuto && !candidate.participateInAuto()) {
            return "OPTED_OUT_OF_AUTO";
        }
        UpstreamProtocol protocol = candidate.protocolFor(profile.operation());
        if (protocol == null) {
            return "OPERATION_NOT_BOUND";
        }
        if (!LlmPlanPolicy.isOperationAllowed(entitlement, profile.operation())
                || !LlmPlanPolicy.isProtocolAllowed(entitlement, protocol)) {
            return "PLAN_PROTOCOL_DISALLOWED";
        }
        String protocolIssue = ProtocolFeatureCompatibility.incompatibilityReason(
                protocol, candidate.providerSettings(), profile);
        if (protocolIssue != null) {
            return protocolIssue;
        }
        for (String requiredTag : profile.requiredTags()) {
            if (!candidate.hasTag(requiredTag)) {
                return "MISSING_TAG:" + requiredTag;
            }
        }
        if (!ignoreApiMaxOutputLimit
                && profile.requestedMaxOutputTokens() != null
                && candidate.maxOutputTokens() != null
                && profile.requestedMaxOutputTokens() > candidate.maxOutputTokens()) {
            return "MAX_OUTPUT_TOKENS_EXCEEDED";
        }
        if (candidate.contextWindow() != null && candidate.contextWindow() > 0L) {
            long effectiveWindow = (long) Math.floor(candidate.contextWindow() * safeRatio);
            long effectiveOutputReserve = profile.requestedMaxOutputTokens() != null
                    ? profile.requestedMaxOutputTokens()
                    : Math.min(outputReserve, candidate.contextWindow() / 2L);
            // 无符号/防溢出比较：避免客户端传入接近 Long.MAX_VALUE 的 max_tokens 触发有符号加法溢出绕过约束。
            if (effectiveOutputReserve > effectiveWindow
                    || profile.estimatedInputTokens() > effectiveWindow - effectiveOutputReserve) {
                return REASON_CONTEXT_WINDOW_INSUFFICIENT;
            }
        }
        return null;
    }

    private String checkRuntimeAvailability(CandidateRuntimeSnapshot runtime) {
        if (runtime == null) {
            return null;
        }
        if (runtime.circuitOpen()) {
            return "CIRCUIT_BREAKER_OPEN";
        }
        if (runtime.cooldownRemainingMs() > 0L) {
            return "IN_COOLDOWN";
        }
        if (runtime.modelRateSaturated()) {
            return "MODEL_RATE_LIMIT_SATURATED";
        }
        if (runtime.budgetUnavailableOrExhausted()) {
            return "MODEL_BUDGET_UNAVAILABLE_OR_EXHAUSTED";
        }
        return null;
    }

    /**
     * 硬过滤输出视图。
     *
     * @param qualified       全部通过硬约束与运行态检查的候选列表
     * @param runtimeDegraded 能力完全兼容但当前运行态不可用（熔断/冷却/限流/预算）的候选列表
     * @param rejected        被淘汰候选及原因明细
     */
    public record FilterOutcome(
            /** 通过全部过滤的合规健康候选列表。 */
            List<RouteCandidateDescriptor> qualified,
            /** 能力兼容但运行态暂不可用的候选列表（用于区分 400 与 503 错误语义）。 */
            List<RouteCandidateDescriptor> runtimeDegraded,
            /** 被过滤候选及淘汰原因。 */
            List<RejectedCandidate> rejected
    ) {
    }

    /**
     * 单个被淘汰候选的原因记录。
     */
    public record RejectedCandidate(
            /** 服务业务 ID。 */
            Long serviceId,
            /** 服务别名。 */
            String modelAlias,
            /** 淘汰原因码。 */
            String reason,
            /** 是否为运行态临时淘汰（true=503类，false=400能力类）。 */
            boolean runtimeOnly
    ) {
    }
}
