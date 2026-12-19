package com.yonagi.verse.modules.billing.domain;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 系统唯一退款单号生成器（格式：{@code BR + yyyyMMddHHmmss + 10 位安全随机字符}，长度 26，
 * 兼作支付宝 {@code out_request_no} 与 Stripe {@code Idempotency-Key}）。
 */
public final class BillingRefundNoGenerator {

    private static final String PREFIX = "BR";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final char[] ALPHABET = "0123456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray();
    private static final int RANDOM_LENGTH = 10;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private BillingRefundNoGenerator() {
    }

    /** 生成全局高熵唯一退款单号（配合数据库 {@code uk_refund_no} 兜底）。 */
    public static String nextRefundNo() {
        return nextRefundNo(Clock.system(SHANGHAI));
    }

    /** 使用指定时钟生成退款单号（便于确定性测试）。 */
    public static String nextRefundNo(Clock clock) {
        StringBuilder sb = new StringBuilder(PREFIX.length() + 14 + RANDOM_LENGTH);
        sb.append(PREFIX);
        sb.append(LocalDateTime.now(clock).format(TS_FORMAT));
        for (int i = 0; i < RANDOM_LENGTH; i++) {
            sb.append(ALPHABET[SECURE_RANDOM.nextInt(ALPHABET.length)]);
        }
        return sb.toString();
    }
}
