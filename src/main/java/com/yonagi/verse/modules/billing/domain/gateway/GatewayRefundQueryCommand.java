package com.yonagi.verse.modules.billing.domain.gateway;

/**
 * 上游支付渠道退款状态查询命令值对象。
 *
 * @param orderNo               本地商户支付订单号
 * @param targetProviderTradeNo 目标退款的渠道成交流水号
 * @param refundNo              系统唯一退款单号（out_request_no / metadata.refundNo）
 * @param providerRefundNo      渠道返回的退款流水号（可空）
 * @param expectedAmountMinor   期望退款金额（用于核对渠道返回金额一致）
 */
public record GatewayRefundQueryCommand(
        String orderNo,
        String targetProviderTradeNo,
        String refundNo,
        String providerRefundNo,
        long expectedAmountMinor) {
}
