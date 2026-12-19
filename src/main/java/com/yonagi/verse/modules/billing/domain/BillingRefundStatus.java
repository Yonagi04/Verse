package com.yonagi.verse.modules.billing.domain;

import java.util.Locale;

/**
 * 支付异常/迟到付款自动退款任务状态机枚举。
 */
public enum BillingRefundStatus {

    /** 已随订单入账同事务落库，等待首次执行原路退款。 */
    PENDING,

    /** 已由执行器抢占租约并正在调用或轮询上游退款结果。 */
    PROCESSING,

    /** 终态：上游渠道已确认原路全额退款成功。 */
    SUCCEEDED,

    /** 终态：自动退款已关闭、命中已履约屏障、确定性业务拒退或重试超上限，需人工介入处理。 */
    MANUAL_REQUIRED;

    /** 是否已进入不再自动重试的终态。 */
    public boolean isTerminal() {
        return this == SUCCEEDED || this == MANUAL_REQUIRED;
    }

    /** 严格解析退款状态码，非法返回 {@code null}。 */
    public static BillingRefundStatus fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (BillingRefundStatus value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}
