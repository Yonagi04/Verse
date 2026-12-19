package com.yonagi.verse.modules.billing.domain.gateway;

/**
 * 渠道退款执行或退款查单归一化状态枚举。
 */
public enum GatewayRefundState {

    /** 渠道明确确认原路退款成功且金额一致。 */
    SUCCEEDED,

    /** 渠道退款处理中（如 Stripe 异步 pending 或支付宝同步延迟），需后续按原退款单号查单复核。 */
    PROCESSING,

    /** 渠道未查到该退款单号对应的退款记录，允许使用原幂等键重新发起退款。 */
    NOT_FOUND,

    /** 渠道返回确定性不可重试业务拒绝或金额不匹配，转人工介入。 */
    FAILED_TERMINAL
}
