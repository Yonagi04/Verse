package com.yonagi.verse.modules.billing.domain.gateway;

import com.yonagi.verse.modules.billing.domain.CheckoutType;

/**
 * 支付渠道创建收银台会话的归一化结果。
 *
 * @param providerSessionId 渠道会话或预下单 ID
 * @param checkoutType      前端交互方式
 * @param checkoutPayload   收银台跳转链接或二维码载荷
 */
public record GatewayCheckoutResult(
        String providerSessionId,
        CheckoutType checkoutType,
        String checkoutPayload) {
}
