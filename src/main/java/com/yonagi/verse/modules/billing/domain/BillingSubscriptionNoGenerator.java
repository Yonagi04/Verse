package com.yonagi.verse.modules.billing.domain;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 租户月付自动续费订阅号生成器（格式：{@code SUB + yyyyMMddHHmmss + 6位安全随机字符}，总长 23 字符 ≤ 32）。
 */
public final class BillingSubscriptionNoGenerator {

    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final char[] ALPHABET = "0123456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int RANDOM_LENGTH = 6;

    private BillingSubscriptionNoGenerator() {
    }

    /** 生成新的业务唯一订阅号。 */
    public static String nextSubscriptionNo(Clock clock) {
        StringBuilder sb = new StringBuilder(23);
        sb.append("SUB").append(LocalDateTime.now(clock).format(TS_FORMAT));
        for (int i = 0; i < RANDOM_LENGTH; i++) {
            sb.append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]);
        }
        return sb.toString();
    }
}
