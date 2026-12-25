package com.yonagi.verse.modules.apikey.web.openapi.dto;

import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.api.CostLimitConfig;

import java.util.List;

/**
 * OpenAPI 单 Key 实时成本预算水位响应体（全部时间字段统一为上海时区秒级 ISO-8601）。
 */
public record OpenApiApiKeyCostStatusRespDTO(
        /** Key 业务标识（字符串化大整数）。 */ String apiKeyId,
        /** 正式生效的成本预算配置。 */ CostLimitConfig costLimit,
        /** 币种代码。 */ String currency,
        /** 预算周期时区。 */ String timezone,
        /** 查询快照时间（上海时区秒级 ISO-8601）。 */ String asOf,
        /** 成本数据完整性状态。 */ String availability,
        /** 当前成本预算状态。 */ String budgetState,
        /** 预计自然恢复时间（上海时区秒级 ISO-8601；无限制为空）。 */ String retryAt,
        /** 固定日、周、月预算周期明细。 */ List<PeriodStatus> periods,
        /** 当前已触发的所有生效限制列表。 */ List<Hit> limits) {

    /** 预算周期明细。 */
    public record PeriodStatus(
            /** 周期类型（daily/weekly/monthly）。 */ String period,
            /** 周期起点（上海时区秒级 ISO-8601）。 */ String periodStart,
            /** 周期终点（上海时区秒级 ISO-8601）。 */ String periodEnd,
            /** 限额金额（整数分字符串）。 */ String limitFen,
            /** 已消费金额（整数分字符串）。 */ String usedCostFen,
            /** 剩余可用金额（整数分字符串）。 */ String remainingCostFen,
            /** 是否达到所填限额。 */ Boolean exceeded,
            /** 是否属于当前生效限制。 */ boolean effective,
            /** 已完成计价的调用次数。 */ String calculatedCount,
            /** 未配置单价的调用次数。 */ String unpricedCount,
            /** 不可计算费用的调用次数。 */ String uncalculableCount,
            /** 不计费调用次数。 */ String notChargeableCount) {
    }

    /** 已触发的预算限制命中记录。 */
    public record Hit(
            /** 限额作用域。 */ String scope,
            /** 触发周期类型。 */ String period,
            /** 周期结束时间（上海时区秒级 ISO-8601）。 */ String periodEnd) {
    }

    /** 将领域 {@link ApiKeyCostStatusRespDTO} 映射并归一化时间字段。 */
    public static OpenApiApiKeyCostStatusRespDTO from(ApiKeyCostStatusRespDTO src) {
        if (src == null) {
            return null;
        }
        List<PeriodStatus> periods = src.periods() == null ? List.of() : src.periods().stream()
                .map(p -> new PeriodStatus(
                        p.period(),
                        OpenApiTimestamps.normalizeIso(p.periodStart()),
                        OpenApiTimestamps.normalizeIso(p.periodEnd()),
                        p.limitFen(),
                        p.usedCostFen(),
                        p.remainingCostFen(),
                        p.exceeded(),
                        p.effective(),
                        p.calculatedCount(),
                        p.unpricedCount(),
                        p.uncalculableCount(),
                        p.notChargeableCount()))
                .toList();
        List<Hit> hits = src.limits() == null ? List.of() : src.limits().stream()
                .map(h -> new Hit(
                        h.scope(),
                        h.period(),
                        OpenApiTimestamps.normalizeIso(h.periodEnd())))
                .toList();
        return new OpenApiApiKeyCostStatusRespDTO(
                src.apiKeyId(),
                src.costLimit(),
                src.currency(),
                src.timezone(),
                OpenApiTimestamps.normalizeIso(src.asOf()),
                src.availability(),
                src.budgetState(),
                OpenApiTimestamps.normalizeIso(src.retryAt()),
                periods,
                hits);
    }
}
