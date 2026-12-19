package com.yonagi.verse.modules.billing.domain;

import java.math.BigDecimal;

/**
 * 支付金额精确转换工具（严禁浮点近似，仅支持精确到最小货币单位 2 位小数）。
 */
public final class BillingMoneyConverter {

    private static final int SCALE = 2;

    private BillingMoneyConverter() {
    }

    /**
     * 将整数最小单位（分/美分）精确格式化为两位小数金额字符串（例如 {@code 29900 -> "299.00"}）。
     *
     * @param amountMinor 最小货币单位整数，必须大于 0
     * @return 标准十进制字符串（非科学计数法）
     */
    public static String minorToMajorString(long amountMinor) {
        if (amountMinor <= 0L) {
            throw new IllegalArgumentException("支付金额必须为正整数");
        }
        return BigDecimal.valueOf(amountMinor, SCALE).toPlainString();
    }

    /**
     * 将渠道返回的主单位十进制金额字符串精确转换为整数最小单位（拒绝超过 2 位有效小数或非正数）。
     *
     * @param rawMajorAmount 渠道金额字符串（如 {@code "299.00"}）
     * @return 精确最小货币单位整数
     */
    public static long majorStringToMinorExact(String rawMajorAmount) {
        if (rawMajorAmount == null || rawMajorAmount.isBlank()) {
            throw new IllegalArgumentException("渠道金额不能为空");
        }
        BigDecimal parsed;
        try {
            parsed = new BigDecimal(rawMajorAmount.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("渠道金额格式非法: " + rawMajorAmount, ex);
        }
        if (parsed.signum() <= 0) {
            throw new IllegalArgumentException("渠道金额必须为正数");
        }
        BigDecimal scaled = parsed.movePointRight(SCALE);
        try {
            return scaled.longValueExact();
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("渠道金额包含不可表示的小数分: " + rawMajorAmount, ex);
        }
    }
}
