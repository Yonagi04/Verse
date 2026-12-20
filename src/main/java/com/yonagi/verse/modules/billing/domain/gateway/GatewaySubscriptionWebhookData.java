package com.yonagi.verse.modules.billing.domain.gateway;

import java.time.LocalDateTime;

/**
 * Webhook 回调携带的订阅/协议扩展数据（非订阅事件时为 {@code null}）。
 */
public record GatewaySubscriptionWebhookData(
        /** 本地订阅号（来自 metadata 或 external_agreement_no，可空）。 */ String subscriptionNo,
        /** 渠道订阅/协议 ID（Stripe sub_xxx / 支付宝 agreement_no）。 */ String providerSubscriptionId,
        /** 渠道客户 ID（Stripe cus_xxx / 支付宝 user_id 或 open_id，可空）。 */ String providerCustomerId,
        /** 渠道发票 ID（Stripe in_xxx，可空）。 */ String providerInvoiceId,
        /** 账单触发原因（Stripe billing_reason：subscription_create / subscription_cycle 等）。 */ String billingReason,
        /** 当前周期开始时间（上海时间，可空）。 */ LocalDateTime periodStart,
        /** 当前周期结束时间（上海时间，可空）。 */ LocalDateTime periodEnd,
        /** Stripe cancel_at_period_end 标志（可空）。 */ Boolean cancelAtPeriodEnd,
        /** 渠道订阅原始状态（active / past_due / canceled / NORMAL / UNSIGN 等）。 */ String providerStatus,
        /** 扣款失败原因码（可空）。 */ String failureCode,
        /** 脱敏失败摘要（可空）。 */ String failureMessage,
        /** Stripe previous_attributes 明确指示 cancel_at_period_end 从 true 翻回 false 时为 true（防乱序误删）。 */
        Boolean cancelAtPeriodEndReverted) {

    /** 兼容 11 参既有构造签名。 */
    public GatewaySubscriptionWebhookData(String subscriptionNo,
                                          String providerSubscriptionId,
                                          String providerCustomerId,
                                          String providerInvoiceId,
                                          String billingReason,
                                          LocalDateTime periodStart,
                                          LocalDateTime periodEnd,
                                          Boolean cancelAtPeriodEnd,
                                          String providerStatus,
                                          String failureCode,
                                          String failureMessage) {
        this(subscriptionNo, providerSubscriptionId, providerCustomerId, providerInvoiceId, billingReason,
                periodStart, periodEnd, cancelAtPeriodEnd, providerStatus, failureCode, failureMessage, null);
    }
}
