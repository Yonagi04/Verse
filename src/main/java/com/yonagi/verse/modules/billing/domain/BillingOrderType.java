package com.yonagi.verse.modules.billing.domain;

import java.util.Locale;

/**
 * 支付订单业务类型。
 */
public enum BillingOrderType {

    /** 租户套餐向上升级（FREE -> STANDARD/PREMIUM 或 STANDARD -> PREMIUM）。 */
    UPGRADE,

    /** 当前付费套餐同档续费（STANDARD 或 PREMIUM）。 */
    RENEW;

    /** 严格解析订单类型，非法返回 {@code null}。 */
    public static BillingOrderType fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (BillingOrderType value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}
