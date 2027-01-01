package com.yonagi.verse.modules.llm.api;

import java.util.List;

/**
 * 智能模型路由跨模块只读能力端口（供演练场工作台读取虚拟路由模型选项与保留别名规则）。
 *
 * <p>严格位于 {@code modules.llm.api}，禁止引用内部 {@code domain}/{@code service} 类型。</p>
 */
public interface LlmRoutingReadPort {

    /**
     * 判断给定模型标识是否属于系统保留的智能路由别名（{@code auto} / {@code auto:*}，忽略首尾空白与大小写）。
     */
    boolean isReservedRouteAlias(String alias);

    /**
     * 判断给定模型标识是否为合法且受支持的智能路由别名（默认 {@code auto}、4 个内置策略别名或语法合法的自定义 {@code auto:<slug>}）。
     */
    boolean isSupportedRouteAlias(String alias);

    /**
     * 将合法路由别名规范化为小写形式（非法或命中保留词时返回 {@code null}）。
     */
    String normalizeRouteAlias(String alias);

    /**
     * 返回路由别名对应的人类可读展示名称（不查租户自定义组表，自定义别名回退为别名本身）。
     */
    String displayNameForAlias(String alias);

    /**
     * 返回指定租户下路由别名对应的人类可读展示名称（自定义路由组优先展示配置名称，已删除时回退为别名）。
     */
    default String displayNameForAlias(Long tenantId, String alias) {
        return displayNameForAlias(alias);
    }

    /**
     * 实时返回当前租户在 PlayGround 工作台可用的虚拟智能路由模型选项。
     *
     * <p>实时校验全局总开关、套餐权益、租户路由策略与可调用 {@code CHAT_COMPLETIONS} 候选池，
     * 并动态聚合候选池的 {@link PlaygroundModelParameterPolicy.ModelCapabilities}，零缓存陈旧延迟。</p>
     *
     * @param tenantId 租户业务 ID
     * @return 可用虚拟路由模型选项列表（不满足条件时返回空列表）
     */
    List<VirtualRouteModelOption> availablePlaygroundAutoOptions(Long tenantId);

    /** 演练场工作台虚拟智能路由模型选项。 */
    record VirtualRouteModelOption(
            /** 规范化路由别名（如 {@code auto} / {@code auto:cost}），作为工作台栏位 {@code serviceId}。 */
            String alias,
            /** 展示名称（如“智能路由 · 默认均衡”）。 */
            String name,
            /** 路由策略编码（{@code DEFAULT} / {@code BALANCED} / {@code COST_FIRST} / {@code QUALITY_FIRST} / {@code LATENCY_FIRST}）。 */
            String strategy,
            /** 面向用户的简短说明。 */
            String description,
            /** 候选池中最大的上下文窗口（可空）。 */
            Long maxContextWindow,
            /** 按合格候选池动态聚合的工作台参数能力（绝不硬编码未配置参数范围）。 */
            PlaygroundModelParameterPolicy.ModelCapabilities aggregatedCapabilities) {
    }
}
