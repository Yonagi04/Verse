package com.yonagi.verse.modules.tenant.api;

import java.time.LocalDateTime;

/**
 * 租户付费套餐到期降级前的纯只读守卫端口（由 {@code billing} 模块实现）。
 *
 * <p>严格保持只读：本接口不执行跨模块写事务，所有对 {@code t_tenant} 的自愈同步均由
 * {@code TenantPlanExpirationService} 在持有 {@code t_tenant FOR UPDATE} 锁后统一完成。</p>
 */
public interface TenantPlanDowngradeGuardPort {

    /**
     * 评估指定到期团队租户当前是否允许降级至免费版。
     *
     * @param tenantId         团队租户业务 ID
     * @param currentExpireAt  {@code t_tenant.plan_expire_at} 当前值
     * @param currentGraceUntil {@code t_tenant.plan_grace_until} 当前值（可空）
     * @param now              当前上海时间
     * @return 只读裁决结果
     */
    DowngradeDecision evaluateDowngrade(Long tenantId,
                                        LocalDateTime currentExpireAt,
                                        LocalDateTime currentGraceUntil,
                                        LocalDateTime now);

    /** 降级前守卫裁决枚举。 */
    enum Action {
        /** 允许按计划降级回免费版。 */
        ALLOW,
        /** 存在在途自动续费扣款或短期渠道缓冲，暂缓降级并推进游标。 */
        DEFER,
        /** 检测到活跃订阅周期领先于租户到期时间，需在租户锁内自愈同步 {@code plan_expire_at}。 */
        SYNC_EXPIRE_AT,
        /** 检测到宽限期订阅存在但租户 {@code plan_grace_until} 缺失或落后，需在租户锁内自愈同步。 */
        SYNC_GRACE_UNTIL
    }

    /** 只读裁决值对象。 */
    record DowngradeDecision(Action action, LocalDateTime targetTime, String reason) {

        /** 允许降级。 */
        public static DowngradeDecision allow(String reason) {
            return new DowngradeDecision(Action.ALLOW, null, reason);
        }

        /** 暂缓降级。 */
        public static DowngradeDecision defer(String reason) {
            return new DowngradeDecision(Action.DEFER, null, reason);
        }

        /** 自愈同步租户到期时间。 */
        public static DowngradeDecision syncExpireAt(LocalDateTime targetExpireAt, String reason) {
            return new DowngradeDecision(Action.SYNC_EXPIRE_AT, targetExpireAt, reason);
        }

        /** 自愈同步租户宽限期截止时间。 */
        public static DowngradeDecision syncGraceUntil(LocalDateTime targetGraceUntil, String reason) {
            return new DowngradeDecision(Action.SYNC_GRACE_UNTIL, targetGraceUntil, reason);
        }
    }
}
