package com.yonagi.verse.modules.llm.domain;

import java.util.Collection;
import java.util.Map;

/**
 * 限流器 — 业务唯一依赖的限流抽象，屏蔽具体实现（Redisson RRateLimiter / Redis 计数）。
 *
 * <p>RPM 为硬限流（请求前精确拦截）；TPM 为软限流（请求前读已结算计数、请求后结算），
 * 两者语义不同，故拆成 {@link #check} 与 {@link #settle} 两段。</p>
 *
 * @author Yonagi
 */
public interface RateLimiter {

    /**
     * 请求前检查：按「租户 → Key → 模型」顺序逐级检查 RPM 与 TPM，
     * 任一维度超限抛 {@code ClientException(A000802)}。
     *
     * @param ctx 三级维度及阈值
     */
    void check(RateLimitContext ctx);

    /**
     * 请求后结算：按真实 usage 累加到三级 TPM 计数（同步，保证「拦后续请求」及时生效）。
     *
     * @param ctx         三级维度及阈值
     * @param totalTokens 本次实际消耗 token 数
     */
    void settle(RateLimitContext ctx, int totalTokens);

    /**
     * 删除目标租户已创建的 RPM 限流器，使下一请求按数据库最新阈值重建。
     * TPM 当前窗口计数不受影响。
     */
    void invalidateTenantRpm(Long tenantId);

    /**
     * 仅检查并扣减租户与 API Key 两级 RPM/TPM（用于智能路由多候选切换，确保租户与 Key 最多扣减 1 次）。
     *
     * @param ctx 租户与 API Key 维度及阈值
     */
    default void checkTenantAndKey(RateLimitContext ctx) {
        check(ctx);
    }

    /**
     * 尝试获取单个模型的 RPM/TPM 配额（先读 TPM 后扣 RPM，不触碰租户与 Key 维度）。
     *
     * @param serviceId LLM 服务业务 ID
     * @param modelRpm  模型级 RPM 上限（为空或非正表示不限）
     * @param modelTpm  模型级 TPM 上限（为空或非正表示不限）
     * @return {@code true} 表示允许放行；{@code false} 表示该模型已达限流上限
     */
    default boolean tryAcquireModel(Long serviceId, Integer modelRpm, Integer modelTpm) {
        return true;
    }

    /**
     * 批量只读探测一组模型在当前分钟窗口的已消耗 RPM 与 TPM（无副作用，供路由阶段软过滤与余量打分）。
     *
     * @param serviceIds 候选服务 ID 集合
     * @return 按服务 ID 索引的当前分钟计数
     */
    default Map<Long, ModelRateUsage> peekModelUsage(Collection<Long> serviceIds) {
        return Map.of();
    }

    /** 单个模型在当前分钟窗口的只读 RPM/TPM 已用量快照。 */
    record ModelRateUsage(
            /** 当前分钟已消耗 RPM。 */
            long currentRpm,
            /** 当前分钟已结算 TPM。 */
            long currentTpm
    ) {
    }
}
