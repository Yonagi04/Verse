package com.yonagi.verse.modules.llm.service.routing;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.routing.LlmRoutingShadowStatsStore;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteShadowReportRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 智能路由影子模式（Shadow Mode）评估报表查询与重置服务。
 *
 * <p>重置操作使用 {@link TransactionTemplate} 在极短事务内完成锁序权鉴并立即释放数据库连接，
 * 随后在事务外同步清理 Redis 日桶，杜绝事务内远程 IO 占连接。</p>
 */
@Service
@RequiredArgsConstructor
public class LlmRoutingShadowReportService {

    private static final int MIN_DAYS = 1;
    private static final int MAX_DAYS = 30;
    private static final int TOP_TRANSITIONS_LIMIT = 10;
    private static final BigDecimal MICRO_FEN_DIVISOR = BigDecimal.valueOf(LlmRoutingShadowStatsStore.MICRO_FEN_SCALE);

    private final TenantAccessPort tenantAccess;
    private final UserDirectoryPort userDirectory;
    private final LlmRoutingProperties properties;
    private final SmartModelRouter smartModelRouter;
    private final LlmRoutingShadowStatsStore statsStore;
    private final LlmServiceMapper serviceMapper;
    private final TransactionTemplate transactionTemplate;

    /**
     * 查询当前租户最近 {@code days}（1~30）天的影子评估汇总报表（成员可读，免费版返回 entitled=false）。
     */
    public LlmRouteShadowReportRespDTO getShadowReport(Long userId, Long tenantId, int days) {
        if (days < MIN_DAYS || days > MAX_DAYS) {
            throw new ClientException("影子评估统计天数须在 1~30 天之间",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        TenantSnapshot tenant = tenantAccess.requireMember(userId, tenantId);
        boolean entitled = tenant.entitlement().smartRoutingEnabled();
        LlmRouteShadowReportRespDTO dto = new LlmRouteShadowReportRespDTO();
        dto.setEntitled(entitled);
        dto.setSampleRate(properties.getShadow().getSampleRate());
        dto.setWindowDays(days);

        if (!entitled) {
            dto.setRoutingEnabled(false);
            dto.setShadowModeEnabled(false);
            dto.setDegraded(false);
            fillEmptyStats(dto);
            return dto;
        }

        RoutePolicyConfig policy = smartModelRouter.resolvePolicy(tenantId);
        boolean routingEnabled = properties.isEnabled() && policy.enabled();
        dto.setRoutingEnabled(routingEnabled);
        dto.setShadowModeEnabled(routingEnabled && policy.defaultGroupEnabled() && policy.shadowModeEnabled());

        LlmRoutingShadowStatsStore.ShadowWindowSnapshot snapshot = statsStore.readWindow(tenantId, days);
        dto.setDegraded(snapshot.degraded());

        long totalSamples = 0L;
        long matchedSamples = 0L;
        long divergedSamples = 0L;
        long pricedSamples = 0L;
        long actualMicroTotal = 0L;
        long shadowMicroTotal = 0L;
        long latencySum = 0L;

        Map<String, Long> complexityTotals = new LinkedHashMap<>();
        Map<String, PairSummary> pairTotals = new HashMap<>();
        List<LlmRouteShadowReportRespDTO.DailyItem> dailyTrend = new ArrayList<>(snapshot.buckets().size());

        for (LlmRoutingShadowStatsStore.DailyBucket bucket : snapshot.buckets()) {
            totalSamples += bucket.samples();
            matchedSamples += bucket.matched();
            divergedSamples += bucket.diverged();
            pricedSamples += bucket.priced();
            actualMicroTotal += bucket.actualMicroFen();
            shadowMicroTotal += bucket.shadowMicroFen();
            latencySum += bucket.latencySumMs();

            bucket.complexityCounts().forEach((tier, count) ->
                    complexityTotals.merge(tier, count, Long::sum));
            bucket.divergentPairs().forEach((pairKey, pb) -> {
                PairSummary acc = pairTotals.computeIfAbsent(pairKey,
                        k -> new PairSummary(k, pb.otherBucket()));
                acc.count += pb.count();
                acc.actualMicro += pb.actualMicroFen();
                acc.shadowMicro += pb.shadowMicroFen();
            });

            LlmRouteShadowReportRespDTO.DailyItem dayItem = new LlmRouteShadowReportRespDTO.DailyItem();
            dayItem.setDate(bucket.date().toString());
            dayItem.setSamples(bucket.samples());
            dayItem.setDivergedSamples(bucket.diverged());
            dayItem.setSampledSavingsFen(microToFenString(bucket.actualMicroFen() - bucket.shadowMicroFen()));
            dailyTrend.add(dayItem);
        }

        dto.setTotalSamples(totalSamples);
        dto.setMatchedSamples(matchedSamples);
        dto.setDivergedSamples(divergedSamples);
        dto.setDivergenceRate(ratioString(divergedSamples, totalSamples));
        dto.setPricedSamples(pricedSamples);
        dto.setSampledActualCostFen(microToFenString(actualMicroTotal));
        dto.setSampledShadowCostFen(microToFenString(shadowMicroTotal));
        long savingsMicro = actualMicroTotal - shadowMicroTotal;
        dto.setSampledSavingsFen(microToFenString(savingsMicro));
        dto.setEstimatedSavingsRate(actualMicroTotal > 0L
                ? BigDecimal.valueOf(savingsMicro)
                .divide(BigDecimal.valueOf(actualMicroTotal), 6, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString()
                : "0");
        dto.setAvgRouteLatencyMs(totalSamples > 0L
                ? BigDecimal.valueOf(latencySum)
                .divide(BigDecimal.valueOf(totalSamples), 2, RoundingMode.HALF_UP).doubleValue()
                : null);

        List<LlmRouteShadowReportRespDTO.ComplexityItem> complexityItems = new ArrayList<>();
        long finalTotal = totalSamples;
        complexityTotals.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry.comparingByKey()))
                .forEach(entry -> {
                    LlmRouteShadowReportRespDTO.ComplexityItem item = new LlmRouteShadowReportRespDTO.ComplexityItem();
                    item.setComplexityTier(entry.getKey());
                    item.setSampleCount(entry.getValue());
                    item.setRatio(ratioString(entry.getValue(), finalTotal));
                    complexityItems.add(item);
                });
        dto.setComplexityDistribution(complexityItems);
        dto.setTopTransitions(buildTopTransitions(tenantId, pairTotals, totalSamples));
        dto.setDailyTrend(dailyTrend);
        return dto;
    }

    /**
     * 清空当前租户的影子模式滚动评估统计（仅管理员 + 标准版/尊享版）。
     *
     * <p>通过短事务执行全局锁序权鉴并立即释放数据库连接，随后在事务外调用 Redis 删除。</p>
     */
    public Boolean resetShadowReport(Long userId, Long tenantId) {
        TransactionTemplate shortTx = new TransactionTemplate(transactionTemplate.getTransactionManager());
        shortTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        shortTx.executeWithoutResult(status -> {
            TenantSnapshot tenant = tenantAccess.lockActiveTenantForShare(tenantId);
            tenantAccess.requireAdmin(userId, tenantId);
            if (userDirectory.lockActiveUserForShare(userId).isEmpty()) {
                throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
            }
            if (!tenant.entitlement().smartRoutingEnabled()) {
                throw new ClientException("当前方案不支持智能模型路由能力，请升级至标准版或尊享版",
                        TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
            }
        });
        statsStore.reset(tenantId);
        return Boolean.TRUE;
    }

    private List<LlmRouteShadowReportRespDTO.TransitionItem> buildTopTransitions(
            Long tenantId, Map<String, PairSummary> pairTotals, long totalSamples) {
        if (pairTotals.isEmpty()) {
            return List.of();
        }
        PairSummary otherSummary = null;
        List<ParsedPair> regular = new ArrayList<>();
        Set<Long> serviceIds = new LinkedHashSet<>();

        for (PairSummary ps : pairTotals.values()) {
            if (ps.otherBucket) {
                otherSummary = ps;
                continue;
            }
            int sep = ps.pairKey.indexOf(':');
            if (sep <= 0 || sep >= ps.pairKey.length() - 1) {
                continue;
            }
            try {
                long actualId = Long.parseLong(ps.pairKey.substring(0, sep));
                long shadowId = Long.parseLong(ps.pairKey.substring(sep + 1));
                regular.add(new ParsedPair(actualId, shadowId, ps));
            } catch (NumberFormatException ignored) {
                // 跳过畸形键
            }
        }
        regular.sort(Comparator.comparingLong((ParsedPair p) -> p.summary().count).reversed()
                .thenComparingLong(ParsedPair::actualId)
                .thenComparingLong(ParsedPair::shadowId));
        List<ParsedPair> top = regular.size() > TOP_TRANSITIONS_LIMIT
                ? regular.subList(0, TOP_TRANSITIONS_LIMIT) : regular;
        for (ParsedPair p : top) {
            serviceIds.add(p.actualId());
            serviceIds.add(p.shadowId());
        }

        Map<Long, LlmServiceDO> serviceById = loadServices(tenantId, serviceIds);
        List<LlmRouteShadowReportRespDTO.TransitionItem> items = new ArrayList<>(top.size() + 1);
        for (ParsedPair p : top) {
            LlmServiceDO actualSvc = serviceById.get(p.actualId());
            LlmServiceDO shadowSvc = serviceById.get(p.shadowId());
            LlmRouteShadowReportRespDTO.TransitionItem item = new LlmRouteShadowReportRespDTO.TransitionItem();
            item.setOtherBucket(false);
            item.setActualServiceId(p.actualId());
            item.setActualModelAlias(actualSvc == null ? "服务 " + p.actualId() : actualSvc.getName());
            item.setActualProvider(actualSvc == null ? null : actualSvc.getProvider());
            item.setShadowServiceId(p.shadowId());
            item.setShadowModelAlias(shadowSvc == null ? "服务 " + p.shadowId() : shadowSvc.getName());
            item.setShadowProvider(shadowSvc == null ? null : shadowSvc.getProvider());
            item.setSampleCount(p.summary().count);
            item.setRatio(ratioString(p.summary().count, totalSamples));
            item.setSampledActualCostFen(microToFenString(p.summary().actualMicro));
            item.setSampledShadowCostFen(microToFenString(p.summary().shadowMicro));
            item.setSampledSavingsFen(microToFenString(p.summary().actualMicro - p.summary().shadowMicro));
            items.add(item);
        }
        if (otherSummary != null && otherSummary.count > 0L) {
            LlmRouteShadowReportRespDTO.TransitionItem other = new LlmRouteShadowReportRespDTO.TransitionItem();
            other.setOtherBucket(true);
            other.setActualModelAlias("其他模型组合");
            other.setShadowModelAlias("汇总");
            other.setSampleCount(otherSummary.count);
            other.setRatio(ratioString(otherSummary.count, totalSamples));
            other.setSampledActualCostFen(microToFenString(otherSummary.actualMicro));
            other.setSampledShadowCostFen(microToFenString(otherSummary.shadowMicro));
            other.setSampledSavingsFen(microToFenString(otherSummary.actualMicro - otherSummary.shadowMicro));
            items.add(other);
        }
        return items;
    }

    private Map<Long, LlmServiceDO> loadServices(Long tenantId, Set<Long> serviceIds) {
        if (serviceIds.isEmpty()) {
            return Map.of();
        }
        List<LlmServiceDO> list = serviceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .in(LlmServiceDO::getServiceId, serviceIds));
        Map<Long, LlmServiceDO> map = new HashMap<>(serviceIds.size());
        if (list != null) {
            for (LlmServiceDO svc : list) {
                map.put(svc.getServiceId(), svc);
            }
        }
        return map;
    }

    private void fillEmptyStats(LlmRouteShadowReportRespDTO dto) {
        dto.setTotalSamples(0L);
        dto.setMatchedSamples(0L);
        dto.setDivergedSamples(0L);
        dto.setDivergenceRate("0");
        dto.setPricedSamples(0L);
        dto.setSampledActualCostFen("0");
        dto.setSampledShadowCostFen("0");
        dto.setSampledSavingsFen("0");
        dto.setEstimatedSavingsRate("0");
        dto.setComplexityDistribution(List.of());
        dto.setTopTransitions(List.of());
        dto.setDailyTrend(List.of());
    }

    private static String microToFenString(long microFen) {
        if (microFen == 0L) {
            return "0";
        }
        return BigDecimal.valueOf(microFen)
                .divide(MICRO_FEN_DIVISOR, 4, RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString();
    }

    private static String ratioString(long numerator, long denominator) {
        if (denominator <= 0L || numerator <= 0L) {
            return "0";
        }
        return BigDecimal.valueOf(numerator)
                .divide(BigDecimal.valueOf(denominator), 6, RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString();
    }

    private static final class PairSummary {
        private final String pairKey;
        private final boolean otherBucket;
        private long count;
        private long actualMicro;
        private long shadowMicro;

        private PairSummary(String pairKey, boolean otherBucket) {
            this.pairKey = pairKey;
            this.otherBucket = otherBucket;
        }
    }

    private record ParsedPair(long actualId, long shadowId, PairSummary summary) {
    }
}
