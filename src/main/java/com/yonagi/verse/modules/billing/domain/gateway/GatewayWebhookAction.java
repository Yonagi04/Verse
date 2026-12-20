package com.yonagi.verse.modules.billing.domain.gateway;

/**
 * 经验签通过的 Webhook 事件归一化业务动作。
 */
public enum GatewayWebhookAction {

    /** 渠道已收款成功，进入入账与履约流程。 */
    PAID,

    /** 渠道买方已授权待服务端 Capture（预留扩展）。 */
    APPROVED_READY_TO_CAPTURE,

    /** 渠道确认交易已关闭或过期。 */
    CLOSED,

    /** 支付宝协议签约成功通知（dut_user_sign）。 */
    SUBSCRIPTION_SIGNED,

    /** 周期自动续费收款成功（Stripe invoice.paid 且 billing_reason=subscription_cycle）。 */
    SUBSCRIPTION_RENEWAL_PAID,

    /** 周期自动续费扣款失败（Stripe invoice.payment_failed 且 billing_reason=subscription_cycle）。 */
    SUBSCRIPTION_RENEWAL_FAILED,

    /** 渠道侧订阅属性变更（Stripe customer.subscription.updated，如 cancel_at_period_end 变化）。 */
    SUBSCRIPTION_UPDATED,

    /** 渠道侧订阅/协议彻底终止或解约（Stripe customer.subscription.deleted / 支付宝 dut_user_unsign）。 */
    SUBSCRIPTION_DELETED,

    /** 非终态或业务不关心的合法事件，仅记录后幂等确认。 */
    IGNORED
}
