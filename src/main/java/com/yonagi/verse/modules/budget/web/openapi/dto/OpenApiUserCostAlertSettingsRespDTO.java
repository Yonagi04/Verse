package com.yonagi.verse.modules.budget.web.openapi.dto;

import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.budget.web.dto.UserCostAlertSettingsRespDTO;

import java.util.List;

/**
 * OpenAPI 个人费用预警设置与当前周期进度响应（全部时间字段归一化为上海时区秒级 ISO-8601）。
 */
public record OpenApiUserCostAlertSettingsRespDTO(
        /** 当前正式预警配置。 */ UserCostAlertSettingsRespDTO.Settings config,
        /** 计价币种（CNY）。 */ String currency,
        /** 统计时区（Asia/Shanghai）。 */ String timezone,
        /** 统计日（YYYY-MM-DD）。 */ String today,
        /** 查询生成时间（上海时区秒级 ISO-8601）。 */ String asOf,
        /** 读模型可用状态。 */ String availability,
        /** 最近汇总更新时间（上海时区秒级 ISO-8601）。 */ String updatedAt,
        /** 最老待办延迟秒数。 */ Long lagSeconds,
        /** 日与周预警周期进度列表。 */ List<UserCostAlertSettingsRespDTO.PeriodUsage> periods,
        /** 个人通知渠道就绪度列表。 */ List<UserCostAlertSettingsRespDTO.ChannelReadiness> readiness) {

    /** 从内部个人预警响应映射并归一化全部时间字段。 */
    public static OpenApiUserCostAlertSettingsRespDTO from(UserCostAlertSettingsRespDTO src) {
        if (src == null) {
            return null;
        }
        List<UserCostAlertSettingsRespDTO.PeriodUsage> normalizedPeriods = src.periods() == null
                ? List.of()
                : src.periods().stream()
                        .map(p -> new UserCostAlertSettingsRespDTO.PeriodUsage(
                                p.period(),
                                OpenApiTimestamps.normalizeIso(p.periodStart()),
                                OpenApiTimestamps.normalizeIso(p.periodEnd()),
                                p.enabled(),
                                p.thresholdFen(),
                                p.knownCostFen(),
                                p.unknownCostCount(),
                                p.costComplete(),
                                p.alertState(),
                                OpenApiTimestamps.normalizeIso(p.triggeredAt())))
                        .toList();
        return new OpenApiUserCostAlertSettingsRespDTO(
                src.config(),
                src.currency(),
                src.timezone(),
                src.today(),
                OpenApiTimestamps.normalizeIso(src.asOf()),
                src.availability(),
                OpenApiTimestamps.normalizeIso(src.updatedAt()),
                src.lagSeconds(),
                normalizedPeriods,
                src.readiness() == null ? List.of() : src.readiness());
    }
}
