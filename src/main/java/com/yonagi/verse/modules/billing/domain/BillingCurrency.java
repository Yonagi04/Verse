package com.yonagi.verse.modules.billing.domain;

import java.util.Locale;

/**
 * 支付货币枚举（均按最小货币单位 2 位小数处理）。
 */
public enum BillingCurrency {

    /** 人民币（最小单位：分）。 */
    CNY("¥", 2),

    /** 美元（最小单位：美分）。 */
    USD("$", 2);

    private final String symbol;
    private final int minorDigits;

    BillingCurrency(String symbol, int minorDigits) {
        this.symbol = symbol;
        this.minorDigits = minorDigits;
    }

    /** 展示货币符号。 */
    public String symbol() {
        return symbol;
    }

    /** 最小货币单位小数位数。 */
    public int minorDigits() {
        return minorDigits;
    }

    /** 严格解析 ISO-4217 币种代码，非法返回 {@code null}。 */
    public static BillingCurrency fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (BillingCurrency value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}
