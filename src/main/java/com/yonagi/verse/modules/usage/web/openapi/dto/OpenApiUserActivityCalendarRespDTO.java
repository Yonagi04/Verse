package com.yonagi.verse.modules.usage.web.openapi.dto;

import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.usage.web.dto.UserModelActivityCalendarRespDTO;

import java.util.List;

/**
 * OpenAPI 本人模型成功调用活动日历响应（全部时间戳归一化为上海时区秒级 ISO-8601）。
 */
public record OpenApiUserActivityCalendarRespDTO(
        /** 范围模式：ROLLING_365 / YEAR。 */ String view,
        /** 自然年模式的年份（ROLLING_365 时为空）。 */ Integer year,
        /** 固定统计时区（Asia/Shanghai）。 */ String timezone,
        /** 统计日（YYYY-MM-DD）。 */ String today,
        /** 区间开始日期（含）。 */ String rangeStart,
        /** 区间结束日期（含）。 */ String rangeEnd,
        /** 已知成功调用总次数（字符串防精度丢失）。 */ String totalSuccessCount,
        /** 读模型可用状态。 */ String availability,
        /** 查询生成时间（上海时区秒级 ISO-8601）。 */ String asOf,
        /** 当前范围最近汇总时间（上海时区秒级 ISO-8601）。 */ String updatedAt,
        /** 最老待办延迟秒数。 */ Long lagSeconds,
        /** 范围内已入库调用是否均已处理。 */ boolean historyComplete,
        /** 合并后的调用处理状态区间。 */ List<UserModelActivityCalendarRespDTO.Coverage> coverage,
        /** 逐日调用统计明细。 */ List<UserModelActivityCalendarRespDTO.Day> days) {

    /** 从内部日历响应映射并归一化时间字段。 */
    public static OpenApiUserActivityCalendarRespDTO from(UserModelActivityCalendarRespDTO src) {
        if (src == null) {
            return null;
        }
        return new OpenApiUserActivityCalendarRespDTO(
                src.view(),
                src.year(),
                src.timezone(),
                src.today(),
                src.rangeStart(),
                src.rangeEnd(),
                src.totalSuccessCount(),
                src.availability(),
                OpenApiTimestamps.normalizeIso(src.asOf()),
                OpenApiTimestamps.normalizeIso(src.updatedAt()),
                src.lagSeconds(),
                src.historyComplete(),
                src.coverage() == null ? List.of() : src.coverage(),
                src.days() == null ? List.of() : src.days());
    }
}
