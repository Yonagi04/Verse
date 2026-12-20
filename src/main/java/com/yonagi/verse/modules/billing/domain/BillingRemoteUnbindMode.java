package com.yonagi.verse.modules.billing.domain;

import java.util.Locale;

/**
 * 渠道远程解约执行模式枚举。
 */
public enum BillingRemoteUnbindMode {

    /** 到期不续（适用于平台管理员主动关闭处于 ACTIVE 的 Stripe 订阅）。 */
    AT_PERIOD_END,

    /** 立即终止并作废未付发票（适用于签约人退出/注销、租户关闭、升级替换、宽限期耗尽及全部支付宝解约）。 */
    IMMEDIATE;

    /** 严格解析远程解约模式，缺省返回 {@link #IMMEDIATE} 以优先防继续扣款。 */
    public static BillingRemoteUnbindMode fromCodeOrImmediate(String raw) {
        if (raw == null || raw.isBlank()) {
            return IMMEDIATE;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (BillingRemoteUnbindMode value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        return IMMEDIATE;
    }
}
