package com.yonagi.verse.modules.llm.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.cache.NoQueryAccess;
import com.yonagi.verse.common.cache.QueryCacheTtl;
import com.yonagi.verse.common.cache.QueryCached;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.llm.infra.entity.LlmPricingPeakPeriodDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServicePricingDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmPricingPeakPeriodMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServicePricingMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 租户级活跃定价规则批量缓存读取器（独立 Bean 避免 Spring AOP 同类自调用）。
 *
 * <p>严格仅加载 {@code effective_to IS NULL} 的当前生效定价版本（行数受租户 {@code maxLlmServices <= 200}
 * 强约束），防止历史定价版本堆积击穿单键缓存上限并彻底消除智能路由的 2N SQL / 5N Redis RTT 风暴。</p>
 */
@Component
@RequiredArgsConstructor
public class TenantPricingRulesCacheReader {

    private final LlmServicePricingMapper pricingMapper;
    private final LlmPricingPeakPeriodMapper peakMapper;

    /**
     * 租户当前全部生效定价版本与对应高峰期规则快照。
     *
     * @param activePrices 当前生效定价版本列表（仅 {@code effective_to IS NULL}）
     * @param peaksByPricingId 按 {@code pricingId} 分组的高峰期规则
     */
    public record ActiveTenantRules(
            /** 当前生效定价版本列表。 */
            List<LlmServicePricingDO> activePrices,
            /** 按定价版本业务 ID 分组的高峰期规则。 */
            Map<Long, List<LlmPricingPeakPeriodDO>> peaksByPricingId
    ) {
    }

    /**
     * 批量加载租户下全部当前生效定价及高峰期规则。
     *
     * @param tenantId 租户业务 ID
     * @return 活跃定价规则快照
     */
    @QueryCached(name = "PricingResolver.loadTenantActiveRules",
            keyPrefix = RedisKeyConstant.LLM_SERVICE_PRICING_TENANT_RULES_KEY,
            seconds = QueryCacheTtl.HOURS_4,
            access = NoQueryAccess.class,
            tables = {"t_llm_service_pricing", "t_llm_pricing_peak_period"})
    public ActiveTenantRules loadActiveRules(Long tenantId) {
        if (tenantId == null) {
            return new ActiveTenantRules(List.of(), Map.of());
        }
        List<LlmServicePricingDO> activePrices = pricingMapper.selectList(
                Wrappers.lambdaQuery(LlmServicePricingDO.class)
                        .eq(LlmServicePricingDO::getTenantId, tenantId)
                        .isNull(LlmServicePricingDO::getEffectiveTo));
        if (activePrices == null || activePrices.isEmpty()) {
            return new ActiveTenantRules(List.of(), Map.of());
        }
        List<Long> pricingIds = activePrices.stream()
                .map(LlmServicePricingDO::getPricingId)
                .distinct()
                .toList();
        if (pricingIds.isEmpty()) {
            return new ActiveTenantRules(activePrices, Map.of());
        }
        Map<Long, List<LlmPricingPeakPeriodDO>> peaks = peakMapper.selectList(
                        Wrappers.lambdaQuery(LlmPricingPeakPeriodDO.class)
                                .in(LlmPricingPeakPeriodDO::getPricingId, pricingIds))
                .stream()
                .collect(Collectors.groupingBy(LlmPricingPeakPeriodDO::getPricingId));
        return new ActiveTenantRules(activePrices, peaks);
    }
}
