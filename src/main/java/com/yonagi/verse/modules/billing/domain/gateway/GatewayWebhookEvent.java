package com.yonagi.verse.modules.billing.domain.gateway;

import java.time.LocalDateTime;

/**
 * 验签通过后的归一化 Webhook 领域事件。
 *
 * @param providerEventId   渠道唯一事件 ID（用于数据库去重）
 * @param eventType         渠道原始事件类型名
 * @param action            归一化业务动作
 * @param orderNo           关联本地商户订单号（非订单事件可空）
 * @param providerSessionId 渠道会话 ID（可空）
 * @param providerTradeNo   渠道成交流水号（空白已归一化为 {@code null}）
 * @param paidAmountMinor   渠道实付金额（最小货币单位整数，非 PAID 可空）
 * @param currency          渠道实付币种代码（大写，非 PAID 可空）
 * @param paidAt            渠道支付时间（上海时间，可空）
 * @param summaryJson       脱敏业务字段摘要 JSON（不含签名/密钥/敏感 PII）
 * @param subscriptionData  可选订阅/协议扩展载荷（单次支付事件为 {@code null}）
 */
public record GatewayWebhookEvent(
        String providerEventId,
        String eventType,
        GatewayWebhookAction action,
        String orderNo,
        String providerSessionId,
        String providerTradeNo,
        Long paidAmountMinor,
        String currency,
        LocalDateTime paidAt,
        String summaryJson,
        GatewaySubscriptionWebhookData subscriptionData) {

    /** 兼容既有单次支付 10 参构造。 */
    public GatewayWebhookEvent(String providerEventId,
                               String eventType,
                               GatewayWebhookAction action,
                               String orderNo,
                               String providerSessionId,
                               String providerTradeNo,
                               Long paidAmountMinor,
                               String currency,
                               LocalDateTime paidAt,
                               String summaryJson) {
        this(providerEventId, eventType, action, orderNo, providerSessionId, providerTradeNo,
                paidAmountMinor, currency, paidAt, summaryJson, null);
    }
}
