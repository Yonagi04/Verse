package com.yonagi.verse.modules.billing.domain.gateway;

import java.time.LocalDateTime;

/**
 * 主动查询渠道侧订阅/协议状态的结果对象。
 */
public record GatewayAgreementQueryResult(
        /** 归一化渠道协议状态。 */ AgreementState state,
        /** 渠道协议/订阅 ID。 */ String providerSubscriptionId,
        /** 渠道客户 ID（可空）。 */ String providerCustomerId,
        /** 渠道最新未付发票 ID（可空）。 */ String latestInvoiceId,
        /** 渠道当前周期开始时间（可空）。 */ LocalDateTime periodStart,
        /** 渠道当前周期结束时间（可空）。 */ LocalDateTime periodEnd,
        /** 渠道原始状态文本。 */ String rawStatus) {

    /** 渠道协议归一化状态。 */
    public enum AgreementState {
        /** 正常生效中。 */
        ACTIVE,
        /** 逾期未付待重试。 */
        PAST_DUE,
        /** 已设定到期不续。 */
        CANCELED_AT_PERIOD_END,
        /** 已彻底解约或取消。 */
        CANCELED,
        /** 渠道不存在该协议。 */
        NOT_FOUND
    }
}
