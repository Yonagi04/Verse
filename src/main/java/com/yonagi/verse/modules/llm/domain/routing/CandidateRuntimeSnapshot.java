package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.usage.api.PricingSnapshot;

/**
 * 单个候选模型在当前路由时刻的实时运行态、限流余量、预算提示与分时定价快照。
 *
 * @param serviceId                  LLM 服务业务 ID
 * @param circuitOpen                熔断器是否处于打开状态
 * @param cooldownRemainingMs        被动冷却剩余毫秒数（0 表示未冷却）
 * @param ewmaTtftMs                 首字延迟 EWMA（毫秒，0 表示无有效样本）
 * @param ewmaE2eMs                  端到端延迟 EWMA（毫秒，0 表示无有效样本）
 * @param sampleCount                近窗有效调用样本数
 * @param recentSuccessRate          近窗成功率（0.0~1.0，无样本默认 1.0）
 * @param rateHeadroomRatio          模型级 RPM/TPM 剩余容量比（0.0~1.0，未限流为 1.0）
 * @param recoveryRampFactor         冷却恢复爬坡因子（0.6~1.0，正常态为 1.0）
 * @param modelRateSaturated         软探测模型级 RPM/TPM 是否已满载
 * @param budgetUnavailableOrExhausted 无锁预算软提示：模型预算是否已耗尽或账本故障不可用
 * @param pricingSnapshot            当前时刻实时解析的分时定价快照（可空或 unpriced）
 * @param ttftSampleCount            近窗有效流式 TTFT 成功样本数（与同步 E2E 样本隔离防单次毛刺误判）
 * @param cooldownReason             当前被动冷却触发原因（未冷却或过期为 {@link CooldownReason#NONE}）
 */
public record CandidateRuntimeSnapshot(
        /** LLM 服务业务 ID。 */
        Long serviceId,
        /** 熔断器是否打开。 */
        boolean circuitOpen,
        /** 被动冷却剩余毫秒数。 */
        long cooldownRemainingMs,
        /** 首字延迟 EWMA（毫秒）。 */
        double ewmaTtftMs,
        /** 端到端延迟 EWMA（毫秒）。 */
        double ewmaE2eMs,
        /** 有效延迟样本数。 */
        long sampleCount,
        /** 近期成功率（0.0~1.0）。 */
        double recentSuccessRate,
        /** 模型级限流剩余容量比（0.0~1.0）。 */
        double rateHeadroomRatio,
        /** 冷却恢复爬坡系数（0.6~1.0）。 */
        double recoveryRampFactor,
        /** 模型级限流是否已饱和。 */
        boolean modelRateSaturated,
        /** 模型级预算是否已知耗尽或不可用。 */
        boolean budgetUnavailableOrExhausted,
        /** 当前时刻分时定价快照。 */
        PricingSnapshot pricingSnapshot,
        /** 有效流式 TTFT 成功样本数。 */
        long ttftSampleCount,
        /** 被动冷却触发原因。 */
        CooldownReason cooldownReason
) {

    public CandidateRuntimeSnapshot {
        if (ttftSampleCount < 0L) {
            ttftSampleCount = 0L;
        }
        if (cooldownReason == null || cooldownRemainingMs <= 0L) {
            cooldownReason = CooldownReason.NONE;
        }
    }

    /** 兼容既有 12 参构造器（有正 TTFT 样本时沿用 {@code sampleCount}，冷却原因默认 {@link CooldownReason#NONE}）。 */
    public CandidateRuntimeSnapshot(Long serviceId,
                                    boolean circuitOpen,
                                    long cooldownRemainingMs,
                                    double ewmaTtftMs,
                                    double ewmaE2eMs,
                                    long sampleCount,
                                    double recentSuccessRate,
                                    double rateHeadroomRatio,
                                    double recoveryRampFactor,
                                    boolean modelRateSaturated,
                                    boolean budgetUnavailableOrExhausted,
                                    PricingSnapshot pricingSnapshot) {
        this(serviceId, circuitOpen, cooldownRemainingMs, ewmaTtftMs, ewmaE2eMs, sampleCount,
                recentSuccessRate, rateHeadroomRatio, recoveryRampFactor, modelRateSaturated,
                budgetUnavailableOrExhausted, pricingSnapshot,
                (Double.isFinite(ewmaTtftMs) && ewmaTtftMs > 0.0D) ? Math.max(0L, sampleCount) : 0L,
                CooldownReason.NONE);
    }

    /** 构造冷启动健康默认快照（无样本、无熔断、无冷却、满容量）。 */
    public static CandidateRuntimeSnapshot healthyDefault(Long serviceId, PricingSnapshot pricing) {
        return new CandidateRuntimeSnapshot(
                serviceId, false, 0L, 0.0D, 0.0D, 0L,
                1.0D, 1.0D, 1.0D, false, false, pricing, 0L, CooldownReason.NONE);
    }
}
