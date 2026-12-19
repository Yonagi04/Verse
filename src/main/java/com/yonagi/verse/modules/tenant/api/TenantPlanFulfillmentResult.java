package com.yonagi.verse.modules.tenant.api;

import java.time.LocalDateTime;

/**
 * 租户套餐已支付订单履约结果。
 *
 * @param outcome        履约结果分类
 * @param oldPlan        履约前套餐等级（永久冲突且租户缺失时可空）
 * @param newPlan        履约后生效套餐等级（永久冲突时可空）
 * @param planVersion    履约后的租户套餐版本号（永久冲突时可空）
 * @param planExpireAt   履约后的租户套餐到期时间（永久冲突时可空）
 * @param conflictReason 永久冲突原因码（非冲突时为 {@code null}）
 */
public record TenantPlanFulfillmentResult(
        Outcome outcome,
        TenantPlanTier oldPlan,
        TenantPlanTier newPlan,
        Long planVersion,
        LocalDateTime planExpireAt,
        String conflictReason) {

    /**
     * 履约结果枚举。
     */
    public enum Outcome {
        /** 本次调用首次完成履约写入。 */
        FULFILLED,
        /** 该订单号此前已完成履约，幂等跳过重复写入。 */
        ALREADY_FULFILLED,
        /** 遇到不可自动恢复的业务冲突（如租户已停用、方案已高于目标档），需转人工退款流程。 */
        PERMANENT_CONFLICT
    }

    /** 构造首次履约成功结果。 */
    public static TenantPlanFulfillmentResult fulfilled(TenantPlanTier oldPlan,
                                                        TenantPlanTier newPlan,
                                                        Long planVersion,
                                                        LocalDateTime planExpireAt) {
        return new TenantPlanFulfillmentResult(Outcome.FULFILLED, oldPlan, newPlan, planVersion, planExpireAt, null);
    }

    /** 构造幂等重复履约结果。 */
    public static TenantPlanFulfillmentResult alreadyFulfilled(TenantPlanTier oldPlan,
                                                               TenantPlanTier newPlan,
                                                               Long planVersion,
                                                               LocalDateTime planExpireAt) {
        return new TenantPlanFulfillmentResult(
                Outcome.ALREADY_FULFILLED, oldPlan, newPlan, planVersion, planExpireAt, null);
    }

    /** 构造不可恢复业务冲突结果。 */
    public static TenantPlanFulfillmentResult permanentConflict(TenantPlanTier currentPlan, String conflictReason) {
        return new TenantPlanFulfillmentResult(
                Outcome.PERMANENT_CONFLICT, currentPlan, null, null, null, conflictReason);
    }
}
