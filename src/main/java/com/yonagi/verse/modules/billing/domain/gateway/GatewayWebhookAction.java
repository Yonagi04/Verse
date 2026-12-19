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

    /** 非终态或业务不关心的合法事件，仅记录后幂等确认。 */
    IGNORED
}
