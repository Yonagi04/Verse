package com.yonagi.verse.modules.budget.web.openapi.dto;

import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.budget.web.dto.CostNotificationReadinessRespDTO;

import java.util.List;

/**
 * OpenAPI 成本告警渠道就绪度响应（时间字段归一化为上海时区秒级 ISO-8601）。
 */
public record OpenApiCostNotificationReadinessRespDTO(
        /** 平台渠道配置就绪状态列表。 */ List<CostNotificationReadinessRespDTO.Channel> channels,
        /** 租户管理员联系方式完备统计。 */ CostNotificationReadinessRespDTO.Administrators administrators,
        /** 查询时间（上海时区秒级 ISO-8601）。 */ String asOf) {

    /** 从内部响应映射并归一化时间字段。 */
    public static OpenApiCostNotificationReadinessRespDTO from(CostNotificationReadinessRespDTO src) {
        if (src == null) {
            return null;
        }
        return new OpenApiCostNotificationReadinessRespDTO(
                src.channels() == null ? List.of() : src.channels(),
                src.administrators(),
                OpenApiTimestamps.normalizeIso(src.asOf()));
    }
}
