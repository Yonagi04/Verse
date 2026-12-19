package com.yonagi.verse.modules.tenant.api;

/**
 * 退款前履约互斥屏障预约命令。
 *
 * @param orderNo      商户支付订单号（全局唯一互斥键）
 * @param tenantId     目标团队租户业务 ID
 * @param operatorId   发起支付的管理员用户 ID
 * @param orderType    订单类型：UPGRADE / RENEW
 * @param fromPlanTier 下单时原套餐快照（若租户行已缺失用于满足非空审计字段，缺省兜底 FREE）
 * @param targetPlan   目标购买套餐等级
 * @param billingCycle 计费周期：MONTHLY / YEARLY
 * @param reasonCode   阻断履约转退款的原因码
 */
public record TenantPlanRefundBarrierCommand(
        String orderNo,
        Long tenantId,
        Long operatorId,
        String orderType,
        String fromPlanTier,
        TenantPlanTier targetPlan,
        String billingCycle,
        String reasonCode) {
}
