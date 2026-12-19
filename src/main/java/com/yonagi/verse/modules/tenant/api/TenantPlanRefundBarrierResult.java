package com.yonagi.verse.modules.tenant.api;

/**
 * 退款前履约互斥屏障结果。
 */
public enum TenantPlanRefundBarrierResult {

    /** 已在数据库层原子写入（或幂等确认存在）ABORTED_FOR_REFUND 墓碑行，允许安全发起原路退款。 */
    BARRIER_RESERVED,

    /** 该订单此前已成功履约生效（status=FULFILLED），严禁发起自动退款。 */
    ALREADY_FULFILLED
}
