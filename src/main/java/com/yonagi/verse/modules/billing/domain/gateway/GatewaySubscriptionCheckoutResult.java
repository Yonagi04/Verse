package com.yonagi.verse.modules.billing.domain.gateway;

import com.yonagi.verse.modules.billing.domain.CheckoutType;

/**
 * 支付渠道创建月付自动续费签约/首月收银会话的结果对象。
 */
public record GatewaySubscriptionCheckoutResult(
        /** 渠道会话 ID（Stripe cs_xxx / 支付宝订阅号）。 */ String providerSessionId,
        /** 渠道客户 ID（Stripe cus_xxx，可空）。 */ String providerCustomerId,
        /** 收银交互类型。 */ CheckoutType checkoutType,
        /** 前端跳转或二维码载荷。 */ String checkoutPayload) {
}
