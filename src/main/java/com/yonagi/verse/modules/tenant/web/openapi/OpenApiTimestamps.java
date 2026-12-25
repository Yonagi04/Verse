package com.yonagi.verse.modules.tenant.web.openapi;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Date;

/**
 * OpenAPI 统一上海时区 ISO-8601 时间戳格式化工具（格式：{@code yyyy-MM-dd'T'HH:mm:ss+08:00}）。
 */
public final class OpenApiTimestamps {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private OpenApiTimestamps() {
    }

    /** 将 {@link Date} 格式化为上海时区 ISO-8601 字符串。 */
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

    /** 将上海时区 {@link LocalDateTime} 格式化为 ISO-8601 字符串。 */
    public static String format(LocalDateTime value) {
        if (value == null) {
            return null;
        }
        return value.atZone(SHANGHAI)
                .toOffsetDateTime()
                .truncatedTo(ChronoUnit.SECONDS)
                .format(FORMATTER);
    }

    /** 将来自内部 DTO 的时间字符串统一归一化为上海时区秒级 ISO-8601 字符串。 */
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
}
