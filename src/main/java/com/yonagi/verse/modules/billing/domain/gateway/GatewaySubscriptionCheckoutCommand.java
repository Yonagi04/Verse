package com.yonagi.verse.modules.billing.domain.gateway;

import com.yonagi.verse.modules.billing.domain.BillingCurrency;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 调用支付渠道创建月付自动续费签约/首月收银会话的命令对象。
 */
public record GatewaySubscriptionCheckoutCommand(
        /** 首月商户订单号。 */ String orderNo,
        /** 系统唯一订阅号（对外作为 external_agreement_no / metadata.subscriptionNo）。 */ String subscriptionNo,
        /** 所属团队租户 ID。 */ Long tenantId,
        /** 签约管理员用户 ID（Stripe Customer 隔离维度）。 */ Long subscriberUserId,
        /** 可复用的同 (tenant, subscriber) 渠道客户 ID（可空）。 */ String existingCustomerId,
        /** 商品标题。 */ String subject,
        /** 货币编码。 */ BillingCurrency currency,
        /** 首月应付金额（最小货币单位整数，享 88 折时为折后价）。 */ long firstMonthAmountMinor,
        /** 常规月付原价（最小货币单位整数）。 */ long recurringAmountMinor,
        /** 首月是否享受 88 折。 */ boolean firstMonthDiscounted,
        /** 支付宝独立签约首次扣款日（PeriodRuleParams.execute_time，1–28 日或次月 1 日）。 */ LocalDate alipayExecuteDate,
        /** 首单支付/签约超时时间（上海时间）。 */ LocalDateTime expiresAt,
        /** 支付/签约完成后可信前端回跳 URL。 */ String returnUrl,
        /** 用户取消后可信前端回跳 URL。 */ String cancelUrl,
        /** 渠道异步通知 URL。 */ String notifyUrl,
        /** 幂等请求键。 */ String idempotencyKey) {
}
