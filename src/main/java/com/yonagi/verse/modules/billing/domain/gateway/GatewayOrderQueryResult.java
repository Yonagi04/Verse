package com.yonagi.verse.modules.billing.domain.gateway;

import java.time.LocalDateTime;

/**
 * 主动向支付渠道查询订单状态的归一化结果。
 *
 * @param state                  归一化交易状态
 * @param providerTradeNo        渠道成交流水号（空白已归一化为 {@code null}）
 * @param paidAmountMinor        实付最小单位金额（非 PAID 可空）
 * @param currency               实付币种（大写，非 PAID 可空）
 * @param paidAt                 支付时间（上海时间，可空）
 * @param rawStatus              渠道原始状态码（脱敏日志用）
 * @param providerSubscriptionId 渠道订阅/协议 ID（订阅模式可空）
 * @param providerCustomerId     渠道客户 ID（订阅模式可空）
 * @param providerInvoiceId      渠道发票 ID（Stripe 订阅模式可空）
 * @param periodStart            渠道周期开始时间（上海时间，可空）
 * @param periodEnd              渠道周期结束时间（上海时间，可空）
 */
public record GatewayOrderQueryResult(
        GatewayPaymentState state,
        String providerTradeNo,
        Long paidAmountMinor,
        String currency,
        LocalDateTime paidAt,
        String rawStatus,
        String providerSubscriptionId,
        String providerCustomerId,
        String providerInvoiceId,
        LocalDateTime periodStart,
        LocalDateTime periodEnd) {

    /** 兼容单次支付 6 参构造。 */
    public GatewayOrderQueryResult(GatewayPaymentState state,
                                   String providerTradeNo,
                                   Long paidAmountMinor,
                                   String currency,
                                   LocalDateTime paidAt,
                                   String rawStatus) {
        this(state, providerTradeNo, paidAmountMinor, currency, paidAt, rawStatus,
                null, null, null, null, null);
    }
}
