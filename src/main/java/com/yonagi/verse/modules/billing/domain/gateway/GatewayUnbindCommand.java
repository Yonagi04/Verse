package com.yonagi.verse.modules.billing.domain.gateway;

import com.yonagi.verse.modules.billing.domain.BillingRemoteUnbindMode;

/**
 * 向渠道发起远程解约/取消订阅命令。
 */
public record GatewayUnbindCommand(
        /** 系统唯一订阅号（支付宝 external_agreement_no）。 */ String subscriptionNo,
        /** 渠道协议/订阅 ID（Stripe sub_xxx / 支付宝 agreement_no）。 */ String providerSubscriptionId,
        /** Stripe 待作废 Open Invoice ID（可空，仅 IMMEDIATE 模式使用）。 */ String providerInvoiceId,
        /** 远程解约模式：AT_PERIOD_END 或 IMMEDIATE。 */ BillingRemoteUnbindMode mode,
        /** 幂等键。 */ String idempotencyKey) {
}
