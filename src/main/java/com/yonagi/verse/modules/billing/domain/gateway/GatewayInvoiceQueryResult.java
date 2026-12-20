package com.yonagi.verse.modules.billing.domain.gateway;

import java.time.LocalDateTime;

/**
 * 主动查询 Stripe 发票状态的结果对象（用于 5xx 超时恢复与 Attempt #6 终结前在途核验）。
 */
public record GatewayInvoiceQueryResult(
        /** 归一化发票状态。 */ InvoiceState state,
        /** 渠道发票 ID。 */ String providerInvoiceId,
        /** 渠道成交流水号（pi_xxx / ch_xxx）。 */ String providerTradeNo,
        /** 实付金额（最小货币单位整数）。 */ Long paidAmountMinor,
        /** 币种编码（大写）。 */ String currency,
        /** 支付时间（上海时间）。 */ LocalDateTime paidAt,
        /** 周期开始时间（可空）。 */ LocalDateTime periodStart,
        /** 周期结束时间（可空）。 */ LocalDateTime periodEnd,
        /** 渠道原始状态。 */ String rawStatus) {

    /** 发票归一化状态。 */
    public enum InvoiceState {
        /** 已支付。 */
        PAID,
        /** 未支付待收款（open / draft）。 */
        OPEN,
        /** 已作废或不可回收（void / uncollectible）。 */
        CLOSED,
        /** 不存在。 */
        NOT_FOUND
    }
}
