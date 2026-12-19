package com.yonagi.verse.modules.tenant.api;

/**
 * 租户套餐已支付订单系统态幂等履约公开端口。
 *
 * <p>供 {@code billing} 模块在验签确认收款后调用，由 {@code tenant} 模块在权威锁序内完成
 * 严格单次套餐升级或续费、到期时间计算、审计动态记录及缓存失效。</p>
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
}
