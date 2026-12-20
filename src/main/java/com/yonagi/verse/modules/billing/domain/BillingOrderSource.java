package com.yonagi.verse.modules.billing.domain;

import java.util.Locale;

/**
 * 支付订单业务来源枚举。
 */
public enum BillingOrderSource {

    /** 管理员手工发起的单次升级或续费订单。 */
    MANUAL,

    /** 管理员开通月付自动续费的首月订单（可享每租户每档位首月 88 折）。 */
    AUTO_RENEW_INITIAL,

    /** 订阅第 2 期及以后的自动续费周期扣款订单（按月付原价）。 */
    AUTO_RENEW_CYCLE;

    /** 严格解析订单来源编码，空值按兼容规则默认为 {@link #MANUAL}，非法返回 {@code null}。 */
    public static BillingOrderSource fromCodeOrManual(String raw) {
        if (raw == null || raw.isBlank()) {
            return MANUAL;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (BillingOrderSource value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}
