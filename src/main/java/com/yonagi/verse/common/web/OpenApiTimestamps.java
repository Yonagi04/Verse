package com.yonagi.verse.common.web;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Date;

/**
 * OpenAPI 统一上海时区秒级 ISO-8601 时间戳格式化与解析工具（格式：{@code yyyy-MM-dd'T'HH:mm:ss+08:00}）。
 */
public final class OpenApiTimestamps {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");

    private OpenApiTimestamps() {
    }

    /** 将 {@link Date} 格式化为上海时区秒级 ISO-8601 字符串。 */
    public static String format(Date value) {
        if (value == null) {
            return null;
        }
        return value.toInstant()
                .atZone(SHANGHAI)
                .toOffsetDateTime()
                .truncatedTo(ChronoUnit.SECONDS)
                .format(FORMATTER);
    }

    /** 将上海时区 {@link LocalDateTime} 格式化为秒级 ISO-8601 字符串。 */
    public static String format(LocalDateTime value) {
        if (value == null) {
            return null;
        }
        return value.atZone(SHANGHAI)
                .toOffsetDateTime()
                .truncatedTo(ChronoUnit.SECONDS)
                .format(FORMATTER);
    }

    /** 将来自内部 DTO 的时间字符串统一归一化为上海时区秒级 ISO-8601 字符串（含补齐整点 `:00` 与截断纳秒）。 */
    public static String normalizeIso(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return OffsetDateTime.parse(trimmed)
                    .atZoneSameInstant(SHANGHAI)
                    .toOffsetDateTime()
                    .truncatedTo(ChronoUnit.SECONDS)
                    .format(FORMATTER);
        } catch (DateTimeParseException ignored) {
            // 继续尝试本地时间或 Instant 格式
        }
        try {
            return format(LocalDateTime.parse(trimmed));
        } catch (DateTimeParseException ignored) {
            // 继续尝试 Instant
        }
        try {
            return Instant.parse(trimmed)
                    .atZone(SHANGHAI)
                    .toOffsetDateTime()
                    .truncatedTo(ChronoUnit.SECONDS)
                    .format(FORMATTER);
        } catch (DateTimeParseException ignored) {
            return trimmed;
        }
    }

    /**
     * 将带时区 {@link OffsetDateTime} 截断至秒精度后转为 {@link Date}，
     * 避免亚秒级精度与 MySQL {@code DATETIME} / 秒级 ISO 输出不一致导致误判过期时间早于旧值。
     */
    public static Date toTruncatedSecondDate(OffsetDateTime value) {
        if (value == null) {
            return null;
        }
        return Date.from(value.toInstant().truncatedTo(ChronoUnit.SECONDS));
    }

    /**
     * 解析灵活 ISO-8601 时间参数（支持带时区偏移、UTC {@code Z} 或上海本地 {@code LocalDateTime}）为上海时区整秒精度 {@link LocalDateTime}，
     * 保证范围校验、查询缓存键、数据库窗口筛选与秒级 ISO-8601 输出口径一致。
     *
     * @param raw 原始时间字符串（为空返回 {@code null}）
     * @return 截断至整秒的上海时区本地时间
     * @throws IllegalArgumentException 当字符串非空但格式非法时抛出
     */
    public static LocalDateTime parseFlexibleShanghaiLocalDateTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return OffsetDateTime.parse(trimmed)
                    .atZoneSameInstant(SHANGHAI)
                    .toLocalDateTime()
                    .truncatedTo(ChronoUnit.SECONDS);
        } catch (DateTimeParseException ignored) {
            // 尝试 Instant / LocalDateTime
        }
        try {
            return Instant.parse(trimmed)
                    .atZone(SHANGHAI)
                    .toLocalDateTime()
                    .truncatedTo(ChronoUnit.SECONDS);
        } catch (DateTimeParseException ignored) {
            // 尝试 LocalDateTime
        }
        try {
            return LocalDateTime.parse(trimmed)
                    .truncatedTo(ChronoUnit.SECONDS);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Invalid ISO-8601 timestamp", ex);
        }
    }
}
