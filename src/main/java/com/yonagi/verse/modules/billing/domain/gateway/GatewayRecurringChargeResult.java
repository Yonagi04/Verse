package com.yonagi.verse.modules.billing.domain.gateway;

import java.time.LocalDateTime;

/**
 * 服务端主动周期扣款或 Stripe Invoice 重试收款的归一化结果。
 */
public record GatewayRecurringChargeResult(
        /** 归一化扣款状态。 */ ChargeState state,
        /** 渠道成交流水号（pi_xxx / ch_xxx / 支付宝 trade_no）。 */ String providerTradeNo,
        /** 渠道发票 ID（Stripe in_xxx）。 */ String providerInvoiceId,
        /** 实付金额（最小货币单位整数）。 */ Long paidAmountMinor,
        /** 实付币种代码（大写）。 */ String currency,
        /** 支付完成时间（上海时间）。 */ LocalDateTime paidAt,
        /** 渠道返回的周期起止时间（可空）。 */ LocalDateTime periodStart,
        /** 渠道返回的周期结束时间（可空）。 */ LocalDateTime periodEnd,
        /** 明确失败或解约原因码（可空）。 */ String failureCode,
        /** 脱敏失败摘要（可空）。 */ String failureMessage) {

    /** 归一化扣款结果枚举。 */
    public enum ChargeState {
        /** 渠道已确认扣款成功。 */
        PAID,
        /** 明确支付失败（余额不足、卡被拒、超限等，应进入/保持 PAST_DUE 并预警）。 */
        FAILED_PAYMENT,
        /** 渠道返回用户已解约或协议失效。 */
        UNBOUND_ON_PROVIDER,
        /** 网关超时、限流、5xx 或交易处理中（结果未知，严禁换单号盲重扣，需先查单核实）。 */
        UNKNOWN_PENDING_QUERY
    }

    /** 构造支付成功结果。 */
    public static GatewayRecurringChargeResult paid(String tradeNo, String invoiceId, Long amountMinor,
                                                    String currency, LocalDateTime paidAt,
                                                    LocalDateTime periodStart, LocalDateTime periodEnd) {
        return new GatewayRecurringChargeResult(
                ChargeState.PAID, tradeNo, invoiceId, amountMinor, currency, paidAt, periodStart, periodEnd, null, null);
    }

    /** 构造明确支付失败结果。 */
    public static GatewayRecurringChargeResult failedPayment(String code, String message) {
        return new GatewayRecurringChargeResult(
                ChargeState.FAILED_PAYMENT, null, null, null, null, null, null, null, code, message);
    }

    /** 构造用户已在支付方解约结果。 */
    public static GatewayRecurringChargeResult unboundOnProvider(String code, String message) {
        return new GatewayRecurringChargeResult(
                ChargeState.UNBOUND_ON_PROVIDER, null, null, null, null, null, null, null, code, message);
    }

    /** 构造结果未知需查单核实结果。 */
    public static GatewayRecurringChargeResult unknownPendingQuery(String code, String message) {
        return new GatewayRecurringChargeResult(
                ChargeState.UNKNOWN_PENDING_QUERY, null, null, null, null, null, null, null, code, message);
    }
}
