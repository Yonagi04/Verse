package com.yonagi.verse.modules.budget.web.openapi.dto;

import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.apikey.api.CostLimitConfig;
import com.yonagi.verse.modules.budget.web.dto.LlmCostStatusRespDTO;

import java.util.List;

/**
 * OpenAPI 模型级实时成本水位响应（时间字段统一归一化为上海时区秒级 ISO-8601；管理员返 {@link Full}，成员返 {@link Summary}）。
 */
public sealed interface OpenApiLlmCostStatusRespDTO {

    /** 管理员可见的模型完整成本水位视图。 */
    record Full(
            /** 模型服务 ID（字符串）。 */ String serviceId,
            /** 可见级别（FULL）。 */ String visibility,
            /** 模型正式成本限额配置。 */ CostLimitConfig costLimit,
            /** 模型正式预警配置。 */ LlmCostStatusRespDTO.Warning costWarning,
            /** 是否具备有效定价资格。 */ boolean pricingEligible,
            /** 计价币种。 */ String currency,
            /** 统计周期时区。 */ String timezone,
            /** 累计消耗来源。 */ List<String> consumptionSources,
            /** 查询快照时间（上海时区秒级 ISO-8601）。 */ String asOf,
            /** 数据完整性状态。 */ String availability,
            /** 预算生效状态。 */ String budgetState,
            /** 预计最晚自然恢复时间（上海时区秒级 ISO-8601）。 */ String retryAt,
            /** 日、周、月周期明细。 */ List<OpenApiTenantCostStatusRespDTO.PeriodStatus> periods,
            /** 当前触发的限额命中列表。 */ List<OpenApiTenantCostStatusRespDTO.Hit> limits) implements OpenApiLlmCostStatusRespDTO {
    }

    /** 普通成员可见的脱敏摘要视图。 */
    record Summary(
            /** 模型服务 ID（字符串）。 */ String serviceId,
            /** 可见级别（SUMMARY）。 */ String visibility,
            /** 预算生效状态。 */ String budgetState,
            /** 预计最晚自然恢复时间（上海时区秒级 ISO-8601）。 */ String retryAt,
            /** 统计周期时区。 */ String timezone,
            /** 查询快照时间（上海时区秒级 ISO-8601）。 */ String asOf,
            /** 当前触发的限额命中列表。 */ List<OpenApiTenantCostStatusRespDTO.Hit> limits,
            /** 面向成员的脱敏状态提示。 */ String message) implements OpenApiLlmCostStatusRespDTO {
    }

    /** 批量模型成本水位包装体。 */
    record Batch(
            /** 模型成本水位结果列表。 */ List<OpenApiLlmCostStatusRespDTO> items) {
    }

    /** 从内部 {@link LlmCostStatusRespDTO} 映射并归一化时间字段。 */
    static OpenApiLlmCostStatusRespDTO from(LlmCostStatusRespDTO src) {
        if (src == null) {
            return null;
        }
        if (src instanceof LlmCostStatusRespDTO.Full full) {
            return new Full(
                    full.serviceId(),
                    full.visibility(),
                    full.costLimit(),
                    full.costWarning(),
                    full.pricingEligible(),
                    full.currency(),
                    full.timezone(),
                    full.consumptionSources() == null ? List.of() : full.consumptionSources(),
                    OpenApiTimestamps.normalizeIso(full.asOf()),
                    full.availability(),
                    full.budgetState(),
                    OpenApiTimestamps.normalizeIso(full.retryAt()),
                    OpenApiTenantCostStatusRespDTO.mapPeriods(full.periods()),
                    OpenApiTenantCostStatusRespDTO.mapHits(full.limits()));
        }
        LlmCostStatusRespDTO.Summary summary = (LlmCostStatusRespDTO.Summary) src;
        return new Summary(
                summary.serviceId(),
                summary.visibility(),
                summary.budgetState(),
                OpenApiTimestamps.normalizeIso(summary.retryAt()),
                summary.timezone(),
                OpenApiTimestamps.normalizeIso(summary.asOf()),
                OpenApiTenantCostStatusRespDTO.mapHits(summary.limits()),
                summary.message());
    }

    /** 映射批量查询结果。 */
    static Batch fromBatch(LlmCostStatusRespDTO.Batch src) {
        List<OpenApiLlmCostStatusRespDTO> items = src == null || src.items() == null
                ? List.of()
                : src.items().stream().map(OpenApiLlmCostStatusRespDTO::from).toList();
        return new Batch(items);
    }
}
