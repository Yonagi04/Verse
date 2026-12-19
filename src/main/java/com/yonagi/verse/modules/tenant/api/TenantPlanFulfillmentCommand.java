package com.yonagi.verse.modules.tenant.api;

/**
 * 租户套餐已支付订单履约命令。
 *
 * @param orderNo      商户业务唯一订单号（幂等键）
 * @param tenantId     目标团队租户业务 ID
 * @param operatorId   发起支付的管理员用户 ID
 * @param orderType    履约类型：{@code UPGRADE} 或 {@code RENEW}
 * @param targetPlan   目标套餐等级（{@code STANDARD} / {@code PREMIUM}）
 * @param billingCycle 计费周期：{@code MONTHLY} 或 {@code YEARLY}
 */
public record TenantPlanFulfillmentCommand(
        String orderNo,
        Long tenantId,
        Long operatorId,
        String orderType,
        TenantPlanTier targetPlan,
        String billingCycle) {
}
