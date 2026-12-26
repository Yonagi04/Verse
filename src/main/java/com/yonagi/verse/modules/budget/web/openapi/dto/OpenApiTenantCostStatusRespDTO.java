package com.yonagi.verse.modules.budget.web.openapi.dto;

import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.api.CostLimitConfig;
import com.yonagi.verse.modules.budget.web.dto.LlmCostStatusRespDTO;
import com.yonagi.verse.modules.budget.web.dto.TenantCostStatusRespDTO;

import java.util.List;

/**
 * OpenAPI 租户级实时成本水位响应（物理裁剪内部 {@code reconciliation} 自动对账字段，
 * 全部时间字段归一化为上海时区秒级 ISO-8601；管理员返 {@link Full}，成员返 {@link Summary}）。
 */
public sealed interface OpenApiTenantCostStatusRespDTO {

    /** 管理员可见的完整租户成本水位视图（不含内部对账摘要）。 */
    record Full(
            /** 租户业务 ID（字符串）。 */ String tenantId,
            /** 可见级别（FULL）。 */ String visibility,
            /** 同快照租户基础设置版本号。 */ String observedSettingsVersion,
            /** 租户成本限额配置。 */ CostLimitConfig costLimit,
            /** 租户成本预警配置。 */ LlmCostStatusRespDTO.Warning costWarning,
            /** 计价币种。 */ String currency,
            /** 统计周期时区。 */ String timezone,
            /** 消耗统计来源。 */ List<String> consumptionSources,
            /** 查询快照时间（上海时区秒级 ISO-8601）。 */ String asOf,
            /** 数据完整性状态。 */ String availability,
            /** 预算生效状态。 */ String budgetState,
            /** 预计最晚自然恢复时间（上海时区秒级 ISO-8601）。 */ String retryAt,
            /** 日、周、月周期明细。 */ List<PeriodStatus> periods,
            /** 当前触发的限额命中列表。 */ List<Hit> limits) implements OpenApiTenantCostStatusRespDTO {
    }

    /** 普通成员可见的脱敏摘要视图（不含金额与预警配置）。 */
    record Summary(
            /** 租户业务 ID（字符串）。 */ String tenantId,
            /** 可见级别（SUMMARY）。 */ String visibility,
            /** 预算生效状态。 */ String budgetState,
            /** 预计最晚自然恢复时间（上海时区秒级 ISO-8601）。 */ String retryAt,
            /** 统计周期时区。 */ String timezone,
            /** 查询快照时间（上海时区秒级 ISO-8601）。 */ String asOf,
            /** 脱敏限额命中列表。 */ List<Hit> limits,
            /** 面向成员的脱敏状态提示。 */ String message) implements OpenApiTenantCostStatusRespDTO {
    }

    /** 预算周期明细。 */
    record PeriodStatus(
            /** 周期类型（DAY/WEEK/MONTH）。 */ String period,
            /** 周期起点（上海时区秒级 ISO-8601）。 */ String periodStart,
            /** 周期终点（上海时区秒级 ISO-8601）。 */ String periodEnd,
            /** 限额金额（整数分字符串）。 */ String limitFen,
            /** 已消费金额（整数分字符串）。 */ String usedCostFen,
            /** 剩余金额（整数分字符串）。 */ String remainingCostFen,
            /** 是否超过限额。 */ Boolean exceeded,
            /** 是否当前生效限制。 */ boolean effective,
            /** 已完成计价调用数。 */ String calculatedCount,
            /** 未配置价格调用数。 */ String unpricedCount,
            /** 不可计算调用数。 */ String uncalculableCount,
            /** 不计费调用数。 */ String notChargeableCount) {
    }

    /** 限额命中项。 */
    record Hit(
            /** 限额作用域。 */ String scope,
            /** 触发周期类型。 */ String period,
            /** 周期结束时间（上海时区秒级 ISO-8601）。 */ String periodEnd) {
    }

    /** 从内部 {@link TenantCostStatusRespDTO} 映射并裁剪 {@code reconciliation} 与归一化时间。 */
    static OpenApiTenantCostStatusRespDTO from(TenantCostStatusRespDTO src) {
        if (src == null) {
            return null;
        }
        if (src instanceof TenantCostStatusRespDTO.Full full) {
            return fromFull(full);
        }
        TenantCostStatusRespDTO.Summary summary = (TenantCostStatusRespDTO.Summary) src;
        return new Summary(
                summary.tenantId(),
                summary.visibility(),
                summary.budgetState(),
                OpenApiTimestamps.normalizeIso(summary.retryAt()),
                summary.timezone(),
                OpenApiTimestamps.normalizeIso(summary.asOf()),
                mapHits(summary.limits()),
                summary.message());
    }

    /** 映射完整管理员视图（物理忽略 {@code reconciliation}）。 */
    static Full fromFull(TenantCostStatusRespDTO.Full full) {
        if (full == null) {
            return null;
        }
        return new Full(
                full.tenantId(),
                full.visibility(),
                full.observedSettingsVersion(),
                full.costLimit(),
                full.costWarning(),
                full.currency(),
                full.timezone(),
                full.consumptionSources() == null ? List.of() : full.consumptionSources(),
                OpenApiTimestamps.normalizeIso(full.asOf()),
                full.availability(),
                full.budgetState(),
                OpenApiTimestamps.normalizeIso(full.retryAt()),
                mapPeriods(full.periods()),
                mapHits(full.limits()));
    }

    static List<PeriodStatus> mapPeriods(List<ApiKeyCostStatusRespDTO.PeriodStatus> src) {
        if (src == null) {
            return List.of();
        }
        return src.stream()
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
    }

    static List<Hit> mapHits(List<ApiKeyCostStatusRespDTO.Hit> src) {
        if (src == null) {
            return List.of();
        }
        return src.stream()
                .map(h -> new Hit(
                        h.scope(),
                        h.period(),
                        OpenApiTimestamps.normalizeIso(h.periodEnd())))
                .toList();
    }
}
