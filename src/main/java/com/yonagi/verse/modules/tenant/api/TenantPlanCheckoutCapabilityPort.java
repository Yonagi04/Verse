package com.yonagi.verse.modules.tenant.api;

/**
 * 租户套餐支付收银能力可用性 SPI。
 *
 * <p>由 {@code billing} 模块实现并注册，供 {@code tenant} 模块在保持无环依赖的前提下，
 * 判断当前是否存在已启用的支付收银渠道以决定升级/续费入口是否开放。</p>
 */
public interface TenantPlanCheckoutCapabilityPort {

    /**
     * 当前是否存在至少一个可发起新单的支付渠道。
     *
     * @return {@code true} 表示开放真实支付下单
     */
    boolean isPaymentCheckoutEnabled();
}
