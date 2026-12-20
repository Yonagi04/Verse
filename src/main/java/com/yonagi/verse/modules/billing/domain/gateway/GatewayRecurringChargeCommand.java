package com.yonagi.verse.modules.billing.domain.gateway;

import com.yonagi.verse.modules.billing.domain.BillingCurrency;

/**
 * 服务端主动发起周期扣款或失败发票重试收款命令。
 */
public record GatewayRecurringChargeCommand(
        /** 本次扣款关联的本地订单号（支付宝 out_trade_no）。 */ String orderNo,
        /** 系统唯一订阅号。 */ String subscriptionNo,
        /** 渠道协议/订阅 ID（支付宝 agreement_no / Stripe sub_xxx）。 */ String providerSubscriptionId,
        /** Stripe 待支付 Open Invoice ID（支付宝为 null）。 */ String providerInvoiceId,
        /** 商品标题。 */ String subject,
        /** 货币编码。 */ BillingCurrency currency,
        /** 扣款金额（最小货币单位整数）。 */ long amountMinor,
        /** 异步通知 URL（支付宝使用）。 */ String notifyUrl,
        /** 严格幂等请求键。 */ String idempotencyKey) {
}
