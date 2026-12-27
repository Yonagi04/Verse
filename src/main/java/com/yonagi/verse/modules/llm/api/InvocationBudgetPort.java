package com.yonagi.verse.modules.llm.api;

import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;

import java.time.Instant;
import java.util.Collection;
import java.util.Set;

/**
 * LLM 调用主链路预算控制与生命周期结算端口，由预算域实现。
 */
public interface InvocationBudgetPort {

    /** 发起前快速预算检查（同步抛出限额或不可用异常）。 */
    void check(UserContext ctx, Long serviceId);

    /** 登记一次同步调用的预算跟踪生命周期。 */
    void begin(UserContext ctx, Long serviceId, String requestId, Instant started);

    /** 登记指定模式（SYNC/STREAM/MEDIA）调用的预算跟踪生命周期。 */
    void begin(UserContext ctx, Long serviceId, String requestId, Instant started, BudgetInvocationMode mode);

    /** 为非流式/媒体调用申请执行许可。 */
    void permit(UserContext ctx, Long serviceId, String requestId);

    /** 为本次物理尝试申请尝试控制令牌。 */
    UpstreamAttemptControl attempt(String requestId);

    /** 携带尝试控制令牌申请上游调用许可。 */
    void permit(UserContext ctx, Long serviceId, String requestId, UpstreamAttemptControl attempt);

    /** 为流式调用准备许可阶段。 */
    void prepareStream(UserContext ctx, Long serviceId, String requestId);

    /** 标记流式调用已进入上游订阅与发送阶段。 */
    void subscribe(String requestId);

    /** 在发出上游请求前持久化物理尝试意图（供成本对账使用）。 */
    Long recordUpstreamIntent(Long tenantId, String requestId, Long serviceId,
                              String provider, ModelOperation operation);

    /** 记录上游拒绝或发送失败的结果证据。 */
    void recordUpstreamRejection(Long attemptId, UpstreamExecutionOutcome outcome);

    /** 判断某不确定上游失败是否应阻断重试或切备用模型。 */
    boolean blocksAmbiguousRetry(UpstreamExecutionOutcome outcome);

    /** 记录上游明确成功完成的规范化用量证据。 */
    void recordUpstreamCompletion(Long attemptId, String requestId, UsageBreakdown usage);

    /** 标记请求进入终态结算收尾阶段。 */
    void finalizing(String requestId);

    /** 判断本次请求是否实际发生过上游调用。 */
    boolean hasUpstream(String requestId);

    /** 查询本次请求记录的上游执行结果。 */
    UpstreamExecutionOutcome outcome(String requestId);

    /** 记录本次调用的阶段性失败原因。 */
    void noteFailure(String requestId, String stage, String code);

    /** 清理尚未触达上游的调用占位状态。 */
    void abandon(UserContext ctx, String requestId);

    /** 将指定调用标记为费用未知状态。 */
    void markUnknown(Long tenantId, Long keyId, String requestId, String reason);

    /** 基于用量事件完成预算结算。 */
    void settle(TokenUsageEvent event);

    /** 基于用量事件与上游完成证明完成预算结算。 */
    void settle(TokenUsageEvent event, UpstreamCompletionProof proof);

    /**
     * 无锁批量只读提示：返回给定模型集合中当前已知预算账本不可用（{@code cost_data_reason != null}）
     * 或已达成本限额的模型服务 ID 集合（仅作智能路由软过滤，执行期仍由 {@link #begin}/{@link #permit} 强一致兜底）。
     *
     * @param tenantId   租户业务 ID
     * @param serviceIds 候选服务业务 ID 集合
     * @return 已知不可用或已达预算限额的服务 ID 集合
     */
    default Set<Long> findKnownUnavailableOrExhaustedModelIds(Long tenantId, Collection<Long> serviceIds) {
        return Set.of();
    }
}
