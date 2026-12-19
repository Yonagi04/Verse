package com.yonagi.verse.modules.billing.domain.gateway;

/**
 * 渠道主动查单返回的归一化交易状态。
 */
public enum GatewayPaymentState {

    /** 渠道侧等待付款。 */
    PENDING,

    /** 买家已授权待服务端执行扣款（如 PayPal Orders v2 APPROVED 预留扩展态）。 */
    APPROVED_READY_TO_CAPTURE,

    /** 渠道已确认收款成功。 */
    PAID,

    /** 渠道交易已关闭、过期或支付失败。 */
    CLOSED,

    /** 渠道侧不存在该订单（如创单超时实际未落地）。 */
    NOT_FOUND
}
