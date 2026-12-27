package com.yonagi.verse.common.web;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 验证 {@link OpenApiTimestamps} 上海时区秒级 ISO-8601 格式化、归一化、秒级截断与灵活解析。
 */
class OpenApiTimestampsTest {

    @Test
    void formatsDateAndLocalDateTimeWithSecondsAndShanghaiOffset() {
        assertNull(OpenApiTimestamps.format((Date) null));
        assertNull(OpenApiTimestamps.format((LocalDateTime) null));

        Date utcInstantWithMillis = Date.from(Instant.parse("2026-12-25T02:00:00.987Z"));
        assertEquals("2026-12-25T10:00:00+08:00", OpenApiTimestamps.format(utcInstantWithMillis));

        LocalDateTime shanghaiWholeMinute = LocalDateTime.of(2026, 12, 25, 10, 0, 0, 456_000_000);
        assertEquals("2026-12-25T10:00:00+08:00", OpenApiTimestamps.format(shanghaiWholeMinute));
    }

    @Test
    void normalizesIsoStringsIncludingMissingSecondsAndNanoseconds() {
        assertNull(OpenApiTimestamps.normalizeIso(null));
        assertNull(OpenApiTimestamps.normalizeIso("   "));
        // BudgetPeriodResolver / OffsetDateTime.toString() 整点会省略 :00，必须补齐
        assertEquals("2026-12-25T10:00:00+08:00", OpenApiTimestamps.normalizeIso("2026-12-25T10:00+08:00"));
        assertEquals("2026-12-25T10:00:00+08:00", OpenApiTimestamps.normalizeIso("2026-12-25T02:00:00.123456789Z"));
        assertEquals("2026-12-25T10:30:00+08:00", OpenApiTimestamps.normalizeIso("2026-12-25T10:30"));
        assertEquals("2026-12-25T10:30:45+08:00", OpenApiTimestamps.normalizeIso("2026-12-25T10:30:45.999"));
        assertEquals("unparseable", OpenApiTimestamps.normalizeIso("unparseable"));
    }

    @Test
    void truncatesOffsetDateTimeToWholeSeconds() {
        assertNull(OpenApiTimestamps.toTruncatedSecondDate(null));

        OffsetDateTime withSubSecond = OffsetDateTime.of(2026, 12, 25, 10, 15, 30, 987_000_000, ZoneOffset.ofHours(8));
        Date truncated = OpenApiTimestamps.toTruncatedSecondDate(withSubSecond);
        assertEquals(Instant.parse("2026-12-25T02:15:30Z"), truncated.toInstant());
    }

    @Test
    void parsesFlexibleIsoTimestampsIntoShanghaiLocalDateTime() {
        assertNull(OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime(null));
        assertNull(OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime("  "));

        // UTC Z (+8h)
        assertEquals(LocalDateTime.of(2026, 12, 25, 10, 0, 0),
                OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime("2026-12-25T02:00:00Z"));
        // +09:00 (-1h)
        assertEquals(LocalDateTime.of(2026, 12, 25, 9, 30, 0),
                OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime("2026-12-25T10:30:00+09:00"));
        // +08:00
        assertEquals(LocalDateTime.of(2026, 12, 25, 8, 15, 0),
                OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime("2026-12-25T08:15:00+08:00"));
        // 本地上海 LocalDateTime
        assertEquals(LocalDateTime.of(2026, 12, 25, 8, 0, 0),
                OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime("2026-12-25T08:00:00"));

        // 亚秒精度统一截断至整秒，与秒级 ISO-8601 输出及缓存键口径一致
        assertEquals(LocalDateTime.of(2026, 12, 25, 10, 0, 0),
                OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime("2026-12-25T02:00:00.987654321Z"));
        assertEquals(LocalDateTime.of(2026, 12, 25, 10, 0, 0),
                OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime("2026-12-25T10:00:00.200+08:00"));
        assertEquals(LocalDateTime.of(2026, 12, 25, 10, 0, 0),
                OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime("2026-12-25T10:00:00.800+08:00"));
        assertEquals(LocalDateTime.of(2026, 12, 25, 8, 0, 0),
                OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime("2026-12-25T08:00:00.456"));

        assertThrows(IllegalArgumentException.class,
                () -> OpenApiTimestamps.parseFlexibleShanghaiLocalDateTime("2026/12/25"));
    }
}
