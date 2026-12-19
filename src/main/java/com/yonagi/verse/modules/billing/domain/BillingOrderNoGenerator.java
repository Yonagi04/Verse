package com.yonagi.verse.modules.billing.domain;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 商户支付订单号生成器（格式：{@code BO + yyyyMMddHHmmss + 10 位安全随机字符}，长度 26，不依赖硬编码节点号）。
 */
public final class BillingOrderNoGenerator {

    private static final String PREFIX = "BO";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final char[] ALPHABET = "0123456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray();
    private static final int RANDOM_LENGTH = 10;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private BillingOrderNoGenerator() {
    }

    /** 生成全局高熵唯一商户订单号（配合数据库 {@code uk_order_no} 兜底）。 */
    public static String nextOrderNo() {
        return nextOrderNo(Clock.system(SHANGHAI));
    }

    /** 使用指定时钟生成商户订单号（便于确定性测试）。 */
    public static String nextOrderNo(Clock clock) {
        StringBuilder sb = new StringBuilder(PREFIX.length() + 14 + RANDOM_LENGTH);
        sb.append(PREFIX);
        sb.append(LocalDateTime.now(clock).format(TS_FORMAT));
        for (int i = 0; i < RANDOM_LENGTH; i++) {
            sb.append(ALPHABET[SECURE_RANDOM.nextInt(ALPHABET.length)]);
        }
        return sb.toString();
    }
}
