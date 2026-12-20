package com.yonagi.verse.modules.tenant.api;

import java.time.LocalDateTime;

/**
 * 租户套餐已支付订单履约命令。
 *
 * @param orderNo               商户业务唯一订单号（幂等键）
 * @param tenantId              目标团队租户业务 ID
 * @param operatorId            发起支付的管理员用户 ID
 * @param orderType             履约类型：{@code UPGRADE} 或 {@code RENEW}
 * @param targetPlan            目标套餐等级（{@code STANDARD} / {@code PREMIUM}）
 * @param billingCycle          计费周期：{@code MONTHLY} 或 {@code YEARLY}
 * @param authoritativeExpireAt 可选渠道权威到期时间（自动续费场景下用于对齐月末/凌晨扣款窗，最终取与自然月计算值的较大值）
 */
public record TenantPlanFulfillmentCommand(
        String orderNo,
        Long tenantId,
        Long operatorId,
        String orderType,
        TenantPlanTier targetPlan,
        String billingCycle,
        LocalDateTime authoritativeExpireAt) {

    /** 兼容单次支付既有 6 参构造（无渠道权威到期覆盖）。 */
    public TenantPlanFulfillmentCommand(String orderNo,
                                        Long tenantId,
                                        Long operatorId,
                                        String orderType,
                                        TenantPlanTier targetPlan,
                                        String billingCycle) {
        this(orderNo, tenantId, operatorId, orderType, targetPlan, billingCycle, null);
    }
}
