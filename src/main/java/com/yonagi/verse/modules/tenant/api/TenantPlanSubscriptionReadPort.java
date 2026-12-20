package com.yonagi.verse.modules.tenant.api;

/**
 * 租户自动续费只读状态查询端口（由 {@code billing} 模块实现，与纯配置的 {@link TenantPlanCheckoutCapabilityPort} 解耦）。
 */
public interface TenantPlanSubscriptionReadPort {

    /** 查询指定团队租户当前是否存在处于 {@code ACTIVE} 状态的自动续费订阅。 */
    boolean hasActiveAutoRenewal(Long tenantId);

    /** 查询指定团队租户当前是否存在处于 {@code PAST_DUE} 宽限期状态的自动续费订阅。 */
    default boolean hasPastDueAutoRenewal(Long tenantId) {
        return false;
    }
}
