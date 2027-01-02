package com.yonagi.verse.modules.llm.service.routing;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 智能模型路由候选资格与控制面代表价格分位统一助手。
 *
 * <p>集中维护两项跨控制面服务（策略页、自定义路由组、用量分析）共享的业务不变量：</p>
 * <ul>
 *     <li>对话路由资格：仅启用了 {@code CHAT_COMPLETIONS} 或 {@code RESPONSES} 能力绑定的服务可参与路由
 *     （镜像历史兜底语义：无能力绑定行默认视为支持 {@code CHAT_COMPLETIONS}）；</li>
 *     <li>控制面相对价格分位：基于租户全部活跃对话模型的代表单价做 min-max 归一化，确保策略页与路由组页展示的
 *     {@code effectiveTier} 口径一致且不被低价 Embedding/Rerank 模型拉偏。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class RoutingModelEligibilityHelper {

    private static final String CURRENCY_CNY = "CNY";
    private static final double EPSILON = 1.0E-9D;

    private final LlmServiceCapabilityMapper capabilityMapper;
    private final PricingResolver pricingResolver;

    /**
     * 从给定服务 ID 集合中筛选具备对话路由能力（{@code CHAT_COMPLETIONS} 或 {@code RESPONSES}）的服务 ID。
     *
     * @param serviceIds 待检查的服务业务 ID 集合
     * @return 保持输入顺序且不可变的合格服务 ID 集合
     */
    public Set<Long> resolveTextGenerationCapableIds(Collection<Long> serviceIds) {
        if (serviceIds == null || serviceIds.isEmpty()) {
            return Set.of();
        }
        List<Long> distinctIds = new ArrayList<>(new LinkedHashSet<>(serviceIds));
        distinctIds.removeIf(id -> id == null || id <= 0L);
        if (distinctIds.isEmpty()) {
            return Set.of();
        }
        List<LlmServiceCapabilityDO> caps = capabilityMapper.selectList(
                Wrappers.lambdaQuery(LlmServiceCapabilityDO.class)
                        .in(LlmServiceCapabilityDO::getServiceId, distinctIds));
        Map<Long, List<LlmServiceCapabilityDO>> byService = new HashMap<>();
        if (caps != null) {
            for (LlmServiceCapabilityDO cap : caps) {
                if (cap != null && cap.getServiceId() != null) {
                    byService.computeIfAbsent(cap.getServiceId(), ignored -> new ArrayList<>()).add(cap);
                }
            }
        }
        Set<Long> eligible = new LinkedHashSet<>();
        for (Long sid : distinctIds) {
            List<LlmServiceCapabilityDO> list = byService.get(sid);
            if (list == null || list.isEmpty()) {
                // 镜像历史兜底语义：无能力绑定行默认支持 CHAT_COMPLETIONS
                eligible.add(sid);
                continue;
            }
            for (LlmServiceCapabilityDO cap : list) {
                if (!Integer.valueOf(1).equals(cap.getEnabled())) {
                    continue;
                }
                if (ModelOperation.CHAT_COMPLETIONS.name().equals(cap.getOperation())
                        || ModelOperation.RESPONSES.name().equals(cap.getOperation())) {
                    eligible.add(sid);
                    break;
                }
            }
        }
        return Collections.unmodifiableSet(eligible);
    }

    /**
     * 批量加载活跃定价并计算租户内合格对话模型的代表价格分位（0.0~1.0）。
     *
     * @param tenantId           租户业务 ID
     * @param eligibleServiceIds 租户内活跃且支持对话路由的服务 ID 集合
     * @param now                定价解析时刻
     * @return 按 {@code serviceId} 索引的相对价格分位映射（样本不足 2 个或价差为 0 时返回空映射）
     */
    public Map<Long, Double> computeRepresentativePricePercentiles(Long tenantId,
                                                                   Collection<Long> eligibleServiceIds,
                                                                   Instant now) {
        if (tenantId == null || eligibleServiceIds == null || eligibleServiceIds.isEmpty()) {
            return Map.of();
        }
        Instant effectiveNow = now == null ? Instant.now() : now;
        Map<Long, PricingSnapshot> pricingByService = pricingResolver.resolveBatch(
                tenantId, eligibleServiceIds, effectiveNow);
        return computeRepresentativePricePercentiles(eligibleServiceIds, pricingByService);
    }

    /**
     * 基于给定的定价快照计算合格对话模型的代表价格分位（纯内存计算）。
     */
    public Map<Long, Double> computeRepresentativePricePercentiles(Collection<Long> eligibleServiceIds,
                                                                   Map<Long, PricingSnapshot> pricingByService) {
        if (eligibleServiceIds == null || eligibleServiceIds.isEmpty() || pricingByService == null) {
            return Map.of();
        }
        Map<Long, Double> representative = new HashMap<>();
        List<Double> values = new ArrayList<>();
        for (Long sid : new LinkedHashSet<>(eligibleServiceIds)) {
            if (sid == null) {
                continue;
            }
            PricingSnapshot snapshot = pricingByService.get(sid);
            if (snapshot == null || !snapshot.priced()) {
                continue;
            }
            if (snapshot.currency() != null && !CURRENCY_CNY.equalsIgnoreCase(snapshot.currency())) {
                continue;
            }
            Double rep = null;
            if (snapshot.billingMode() == BillingMode.REQUEST && snapshot.requestPriceFen() != null) {
                rep = snapshot.requestPriceFen().doubleValue();
            } else if (snapshot.cacheMissInputPriceFen() != null && snapshot.outputPriceFen() != null) {
                BigDecimal blended = snapshot.cacheMissInputPriceFen()
                        .add(snapshot.outputPriceFen().multiply(BigDecimal.valueOf(2L)));
                rep = blended.doubleValue();
            }
            if (rep != null && Double.isFinite(rep)) {
                representative.put(sid, rep);
                values.add(rep);
            }
        }
        Map<Long, Double> ranks = new HashMap<>();
        if (values.size() <= 1) {
            return ranks;
        }
        values.sort(Double::compareTo);
        double min = values.getFirst();
        double max = values.getLast();
        if (Math.abs(max - min) < EPSILON) {
            return ranks;
        }
        representative.forEach((sid, val) ->
                ranks.put(sid, Math.max(0.0D, Math.min(1.0D, (val - min) / (max - min)))));
        return ranks;
    }
}
