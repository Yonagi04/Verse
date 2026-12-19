package com.yonagi.verse.modules.billing.domain.gateway;

import com.yonagi.verse.modules.billing.domain.BillingCurrency;

/**
 * 上游支付渠道原路退款命令值对象。
 *
 * @param orderNo               本地商户支付订单号（out_trade_no）
 * @param providerSessionId     渠道预下单/会话 ID（部分渠道回查用）
 * @param targetProviderTradeNo 目标退款的渠道成交流水号（如支付宝 trade_no / Stripe pi_xxx）
 * @param refundNo              系统唯一不可变退款单号（作为渠道幂等键 out_request_no / Idempotency-Key）
 * @param currency              币种
 * @param refundAmountMinor     原路退款金额（最小货币单位整数，严格等于渠道实付金额）
 * @param reasonCode            触发退款原因码
 */
public record GatewayRefundCommand(
        String orderNo,
        String providerSessionId,
        String targetProviderTradeNo,
        String refundNo,
        BillingCurrency currency,
        long refundAmountMinor,
        String reasonCode) {
}
