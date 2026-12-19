package com.yonagi.verse.modules.billing.domain.gateway;

import java.time.LocalDateTime;

/**
 * 主动向支付渠道查询订单状态的归一化结果。
 *
 * @param state           归一化交易状态
 * @param providerTradeNo 渠道成交流水号（空白已归一化为 {@code null}）
 * @param paidAmountMinor 实付最小单位金额（非 PAID 可空）
 * @param currency        实付币种（大写，非 PAID 可空）
 * @param paidAt          支付时间（上海时间，可空）
 * @param rawStatus       渠道原始状态码（脱敏日志用）
 */
public record GatewayOrderQueryResult(
        GatewayPaymentState state,
        String providerTradeNo,
        Long paidAmountMinor,
        String currency,
        LocalDateTime paidAt,
        String rawStatus) {
}
