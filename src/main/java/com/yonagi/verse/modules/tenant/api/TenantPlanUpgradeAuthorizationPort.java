package com.yonagi.verse.modules.tenant.api;

/**
 * 租户套餐升级前置授权扩展点。
 *
 * <p>Phase 1 默认实现由环境开关控制直连放行；Phase 2 接入付费订阅后，可替换为已支付订单核验实现，
 * 无需重写 {@code TenantPlanUpgradeService} 核心事务编排。</p>
 */
public interface TenantPlanUpgradeAuthorizationPort {

    /**
     * 校验本次升级操作是否满足商业授权前提；不满足时抛出业务异常。
     *
     * @param tenantId     目标团队租户 ID
     * @param operatorId   发起升级的管理员用户 ID
     * @param currentPlan  当前生效套餐
     * @param targetPlan   目标升级套餐
     * @param billingCycle 计费周期（MONTHLY / YEARLY）
     */
    void authorizeUpgrade(Long tenantId, Long operatorId,
                          TenantPlanTier currentPlan, TenantPlanTier targetPlan,
                          String billingCycle);
}
