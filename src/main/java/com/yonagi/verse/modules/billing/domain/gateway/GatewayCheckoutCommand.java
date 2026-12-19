package com.yonagi.verse.modules.billing.domain.gateway;

import com.yonagi.verse.modules.billing.domain.BillingCurrency;

import java.time.LocalDateTime;

/**
 * 调用支付渠道创建收银台会话的统一命令。
 *
 * @param orderNo         本地商户唯一订单号
 * @param tenantId        所属团队租户 ID
 * @param subject         商品标题
 * @param currency        货币编码
 * @param amountMinor     应付最小货币单位金额
 * @param expiresAt       本地订单支付截止时间（上海时间）
 * @param returnUrl       支付完成后的可信前端回跳 URL
 * @param cancelUrl       用户取消支付后的可信前端回跳 URL
 * @param notifyUrl       渠道异步通知 URL（由配置的 {@code notify-base-url} 拼装）
 * @param idempotencyKey  幂等请求键
 */
public record GatewayCheckoutCommand(
        String orderNo,
        Long tenantId,
        String subject,
        BillingCurrency currency,
        long amountMinor,
        LocalDateTime expiresAt,
        String returnUrl,
        String cancelUrl,
        String notifyUrl,
        String idempotencyKey) {
}
