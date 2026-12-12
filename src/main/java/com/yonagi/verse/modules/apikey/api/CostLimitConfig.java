package com.yonagi.verse.modules.apikey.api;

import java.math.BigDecimal;

/** 正式配置；全部金额为整数分字符串。 */
public record CostLimitConfig(
        /** 开关。 */ boolean enabled,
        /** 日限额。 */ String dailyLimitFen,
        /** 周限额。 */ String weeklyLimitFen,
        /** 月限额。 */ String monthlyLimitFen,
        /** 配置版本。 */ String version) {

    public static CostLimitConfig of(Boolean enabled, BigDecimal dailyLimitFen,
                                     BigDecimal weeklyLimitFen, BigDecimal monthlyLimitFen, Long version) {
        return new CostLimitConfig(Boolean.TRUE.equals(enabled), amount(dailyLimitFen),
                amount(weeklyLimitFen), amount(monthlyLimitFen),
                String.valueOf(version == null ? 0L : version));
    }

    private static String amount(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }
}
