package com.yonagi.verse.modules.billing.domain;

import java.util.Locale;

/**
 * 租户支付订单状态机枚举。
 */
public enum BillingOrderStatus {

    /** 本地预占已提交，正在调用上游创建收银台会话。 */
    INIT,

    /** 上游创单成功，等待管理员付款。 */
    PENDING,

    /** 已验签确认渠道收款成功且金额币种一致，待履约。 */
    PAID,

    /** 终态：租户套餐升级或续费已成功生效。 */
    FULFILLED,

    /** 终态：管理员在支付前主动取消且渠道确认未支付。 */
    CANCELED,

    /** 终态：超过支付截止时间且查单确认未支付并已关单。 */
    EXPIRED,

    /** 终态：上游创单拒单或渠道确认交易关闭/支付失败。 */
    FAILED,

    /** 异常终态：自动退款关闭、不支持自动退款或重试耗尽，需人工介入退款。 */
    REFUND_REQUIRED,

    /** 非终态：已落库退款指令，自动原路退款正在执行或等待补偿查单确认中。 */
    REFUNDING,

    /** 终态：上游渠道已确认原路全额退款成功。 */
    REFUNDED;

    /** 是否属于占用同租户单活跃单唯一约束的状态。 */
    public boolean isActive() {
        return this == INIT || this == PENDING;
    }

    /** 是否已进入不再常规自动推进的终态（REFUNDING 仍处自动退款推进中，非终态）。 */
    public boolean isTerminal() {
        return this == FULFILLED || this == CANCELED || this == EXPIRED
                || this == FAILED || this == REFUND_REQUIRED || this == REFUNDED;
    }

    /** 是否属于已关闭且未履约状态（用于判断是否允许复查迟到付款）。 */
    public boolean isClosedWithoutPayment() {
        return this == CANCELED || this == EXPIRED || this == FAILED;
    }

    /** 是否已进入终态或退款流转（供重复 Webhook 幂等短路判定）。 */
    public boolean isWebhookSettled() {
        return isTerminal() || this == REFUNDING;
    }

    /** 严格解析状态码，非法返回 {@code null}。 */
    public static BillingOrderStatus fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (BillingOrderStatus value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}
