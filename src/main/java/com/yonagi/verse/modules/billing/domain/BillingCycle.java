package com.yonagi.verse.modules.billing.domain;

import java.util.Locale;

/**
 * 套餐支付计费周期。
 */
public enum BillingCycle {

    /** 按自然月计费。 */
    MONTHLY("按月"),

    /** 按自然年计费。 */
    YEARLY("按年");

    private final String displayName;

    BillingCycle(String displayName) {
        this.displayName = displayName;
    }

    /** 中文展示名称。 */
    public String displayName() {
        return displayName;
    }

    /** 严格解析计费周期，非法返回 {@code null}。 */
    public static BillingCycle fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (BillingCycle value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}
