package com.yonagi.verse.modules.tenant.api;

import java.time.LocalDateTime;

/**
 * 租户套餐已支付订单系统态幂等履约公开端口。
 *
 * <p>供 {@code billing} 模块在验签确认收款后调用，由 {@code tenant} 模块在权威锁序内完成
 * 严格单次套餐升级或续费、到期时间计算、宽限期同步、审计动态记录及缓存失效。</p>
 */
public interface TenantPlanFulfillmentPort {

    /**
     * 执行已支付订单的幂等套餐履约。
     *
     * @param command 履约命令（含唯一 {@code orderNo}）
     * @return 履约结果（首次成功、幂等已履约或永久业务冲突）
     */
    TenantPlanFulfillmentResult fulfillPaidOrder(TenantPlanFulfillmentCommand command);

    /**
     * 退款前原子预约履约阻断墓碑屏障（与 {@link #fulfillPaidOrder} 共用同一锁序与唯一键，
     * 数学上杜绝并发竞态下“既开通套餐又自动退款”）。
     *
     * @param command 退款屏障预约命令
     * @return 若已写入或幂等确认存在墓碑则返回 {@link TenantPlanRefundBarrierResult#BARRIER_RESERVED}；
     *         若该订单此前已成功履约则返回 {@link TenantPlanRefundBarrierResult#ALREADY_FULFILLED}
     */
    TenantPlanRefundBarrierResult reserveRefundBarrier(TenantPlanRefundBarrierCommand command);

    /**
     * 同步或清空指定团队租户的自动续费扣款失败宽限截止时间（{@code plan_grace_until}）。
     *
     * @param tenantId   团队租户业务 ID
     * @param graceUntil 宽限截止时间（上海时间），传入 {@code null} 表示清除宽限期
     */
    default void updatePlanGraceUntil(Long tenantId, LocalDateTime graceUntil) {
    }

    /**
     * 读取指定租户当前的套餐到期时间快照（供续费转自动续费 7 天窗校验与周期对齐使用）。
     *
     * @param tenantId 团队租户业务 ID
     * @return 当前 {@code plan_expire_at}（可空）
     */
    default LocalDateTime findPlanExpireAt(Long tenantId) {
        return null;
    }
}
