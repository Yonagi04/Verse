package com.yonagi.verse.modules.billing.domain;

import java.util.Locale;

/**
 * 支持的支付供应商枚举。
 */
public enum PaymentProviderType {

    /** 支付宝电脑网站支付。 */
    ALIPAY("alipay", "支付宝"),

    /** Stripe Checkout（国际银行卡与多币种收银台）。 */
    STRIPE("stripe", "Stripe 国际卡");

    private final String pathKey;
    private final String displayName;

    PaymentProviderType(String pathKey, String displayName) {
        this.pathKey = pathKey;
        this.displayName = displayName;
    }

    /** Webhook 路由路径标识（小写）。 */
    public String pathKey() {
        return pathKey;
    }

    /** 面向前端展示的中文渠道名称。 */
    public String displayName() {
        return displayName;
    }

    /** 严格解析供应商编码或路径标识，非法返回 {@code null}。 */
    public static PaymentProviderType fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (PaymentProviderType type : values()) {
            if (type.name().equals(normalized) || type.pathKey.equalsIgnoreCase(raw.trim())) {
                return type;
            }
        }
        return null;
    }
}
