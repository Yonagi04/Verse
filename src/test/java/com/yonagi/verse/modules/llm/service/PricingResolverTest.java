package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import com.yonagi.verse.common.cache.QueryCache;
import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricePeriodType;
import com.yonagi.verse.modules.llm.infra.entity.LlmPricingPeakPeriodDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServicePricingDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmPricingPeakPeriodMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServicePricingMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PricingResolverTest {
    private static final long TENANT_ID = 20L;
    private static final long SERVICE_ID = 30L;
    private static final LocalDateTime SWITCH_TIME = LocalDateTime.parse("2026-11-02T00:00:00");
    private final LlmServicePricingMapper prices = mock(LlmServicePricingMapper.class);
    private final LlmPricingPeakPeriodMapper peaks = mock(LlmPricingPeakPeriodMapper.class);
    private final QueryCache cache = mock(QueryCache.class);
    private final PricingResolver resolver = new PricingResolver(prices, peaks, cache);

    @BeforeEach
    void useRulesLoadedByService() {
        when(cache.read(eq("pricing-rules"), anyString(), eq(List.of(TENANT_ID, SERVICE_ID)),
                eq(PricingResolver.Rules.class), anyList(), anyLong(), any()))
                .thenAnswer(call -> call.<Supplier<PricingResolver.Rules>>getArgument(6).get());
    }

    @ParameterizedTest
    @CsvSource({
            "2026-11-01T15:59:59Z,1,BASE,10,4,20",
            "2026-11-01T16:00:00Z,2,BASE,30,30,40",
            "2026-11-02T00:59:59Z,2,BASE,30,30,40",
            "2026-11-02T01:00:00Z,2,PEAK,60,15,80",
            "2026-11-02T01:59:59Z,2,PEAK,60,15,80",
            "2026-11-02T02:00:00Z,2,BASE,30,30,40",
            "2026-11-03T01:00:00Z,2,BASE,30,30,40"
    })
    void usesRequestTimeForVersionAndShanghaiPeakBoundaries(String startedAt, long pricingId, PricePeriodType period,
                                                            BigDecimal miss, BigDecimal hit, BigDecimal output) {
        LlmServicePricingDO current = tokenPrice(2L, SWITCH_TIME, null, "30", null, "40");
        LlmServicePricingDO previous = tokenPrice(1L, SWITCH_TIME.minusDays(1), SWITCH_TIME, "10", "4", "20");
        when(prices.selectList(any())).thenReturn(List.of(current, previous));
        when(peaks.selectList(any())).thenReturn(List.of(mondayPeak()));

        PricingSnapshot result = resolver.resolve(TENANT_ID, SERVICE_ID, Instant.parse(startedAt));

        assertEquals(pricingId, result.pricingId());
        assertEquals(BillingMode.TOKEN, result.billingMode());
        assertEquals(period, result.periodType());
        assertEquals(period == PricePeriodType.PEAK ? 5L : null, result.periodId());
        assertEquals(miss, result.cacheMissInputPriceFen());
        assertEquals(hit, result.cacheHitInputPriceFen());
        assertEquals(output, result.outputPriceFen());
        assertEquals(pricingId == 1L ? Instant.parse("2026-11-01T16:00:00Z") : null, result.effectiveTo());
    }

    @Test
    void expiredVersionDoesNotPriceARequestInAConfigurationGap() {
        when(prices.selectList(any())).thenReturn(List.of(
                tokenPrice(2L, SWITCH_TIME.plusDays(1), null, "30", null, "40"),
                tokenPrice(1L, SWITCH_TIME.minusDays(1), SWITCH_TIME, "10", "4", "20")));
        when(peaks.selectList(any())).thenReturn(List.of());

        PricingSnapshot result = resolver.resolve(TENANT_ID, SERVICE_ID, Instant.parse("2026-11-01T16:00:00Z"));

        assertFalse(result.priced());
        assertNull(result.requestPriceFen());
    }

    @Test
    void noConfiguredVersionsProducesAnUnpricedSnapshotWithoutLookingUpPeakRules() {
        when(prices.selectList(any())).thenReturn(List.of());

        PricingSnapshot result = resolver.resolve(TENANT_ID, SERVICE_ID, Instant.parse("2026-11-01T16:00:00Z"));

        assertFalse(result.priced());
        assertNull(result.effectiveFrom());
        verifyNoInteractions(peaks);
    }

    @Test
    void requestModeUsesThePeakRequestPriceWithoutSynthesizingTokenRates() {
        LlmServicePricingDO price = new LlmServicePricingDO();
        price.setPricingId(2L);
        price.setBillingMode(BillingMode.REQUEST.name());
        price.setCurrency("CNY");
        price.setEffectiveFrom(SWITCH_TIME);
        price.setBaseRequestPriceFen(new BigDecimal("2"));
        LlmPricingPeakPeriodDO peak = mondayPeak();
        peak.setPeakCacheMissInputPriceFen(null);
        peak.setPeakCacheHitInputPriceFen(null);
        peak.setPeakOutputPriceFen(null);
        peak.setPeakRequestPriceFen(new BigDecimal("3.5"));
        when(prices.selectList(any())).thenReturn(List.of(price));
        when(peaks.selectList(any())).thenReturn(List.of(peak));

        PricingSnapshot peakSnapshot = resolver.resolve(TENANT_ID, SERVICE_ID, Instant.parse("2026-11-02T01:00:00Z"));
        PricingSnapshot baseSnapshot = resolver.resolve(TENANT_ID, SERVICE_ID, Instant.parse("2026-11-02T02:00:00Z"));

        assertEquals(BillingMode.REQUEST, peakSnapshot.billingMode());
        assertEquals(new BigDecimal("3.5"), peakSnapshot.requestPriceFen());
        assertEquals(new BigDecimal("2"), baseSnapshot.requestPriceFen());
        assertNull(peakSnapshot.cacheHitInputPriceFen());
    }

    @Test
    void resolveBaseBatchAlwaysReturnsBasePriceIgnoringPeakAndFiltersFutureVersions() {
        LocalDateTime nowShanghai = LocalDateTime.now(PricingResolver.SHANGHAI);
        // 30L：存在旧版本与更新的活跃版本，且配置了覆盖全周全天的高峰规则 -> resolveBaseBatch 仍必须返回最新版本的 BASE 价
        LlmServicePricingDO olderActive = tokenPrice(10L, nowShanghai.minusDays(10), null, "5", "2", "10");
        olderActive.setServiceId(30L);
        LlmServicePricingDO latestActive = tokenPrice(11L, nowShanghai.minusDays(1), null, "30", null, "40");
        latestActive.setServiceId(30L);
        // 31L：未来生效定价 -> 未生效视为 unpriced
        LlmServicePricingDO futureActive = tokenPrice(12L, nowShanghai.plusHours(2), null, "50", "25", "80");
        futureActive.setServiceId(31L);

        LlmPricingPeakPeriodDO allDayPeak = new LlmPricingPeakPeriodDO();
        allDayPeak.setPeriodId(99L);
        allDayPeak.setPricingId(11L);
        allDayPeak.setWeekdayMask(0b1111111);
        allDayPeak.setStartMinute(0);
        allDayPeak.setEndMinute(1440);
        allDayPeak.setPeakCacheMissInputPriceFen(new BigDecimal("999"));
        allDayPeak.setPeakCacheHitInputPriceFen(new BigDecimal("500"));
        allDayPeak.setPeakOutputPriceFen(new BigDecimal("1999"));

        when(prices.selectList(any())).thenReturn(List.of(olderActive, latestActive, futureActive));
        when(peaks.selectList(any())).thenReturn(List.of(allDayPeak));

        var batch = resolver.resolveBaseBatch(TENANT_ID, List.of(30L, 31L, 32L));

        PricingSnapshot s30 = batch.get(30L);
        assertEquals(11L, s30.pricingId());
        assertEquals(PricePeriodType.BASE, s30.periodType());
        assertNull(s30.periodId());
        assertEquals(new BigDecimal("30"), s30.cacheMissInputPriceFen());
        assertEquals(new BigDecimal("30"), s30.cacheHitInputPriceFen());
        assertEquals(new BigDecimal("40"), s30.outputPriceFen());

        assertFalse(batch.get(31L).priced());
        assertFalse(batch.get(32L).priced());
    }

    private static LlmServicePricingDO tokenPrice(long id, LocalDateTime from, LocalDateTime to,
                                                   String miss, String hit, String output) {
        LlmServicePricingDO price = new LlmServicePricingDO();
        price.setPricingId(id);
        price.setBillingMode(BillingMode.TOKEN.name());
        price.setCurrency("CNY");
        price.setEffectiveFrom(from);
        price.setEffectiveTo(to);
        price.setBaseCacheMissInputPriceFen(new BigDecimal(miss));
        price.setBaseCacheHitInputPriceFen(hit == null ? null : new BigDecimal(hit));
        price.setBaseOutputPriceFen(new BigDecimal(output));
        return price;
    }

    private static LlmPricingPeakPeriodDO mondayPeak() {
        LlmPricingPeakPeriodDO peak = new LlmPricingPeakPeriodDO();
        peak.setPricingId(2L);
        peak.setPeriodId(5L);
        peak.setWeekdayMask(1);
        peak.setStartMinute(9 * 60);
        peak.setEndMinute(10 * 60);
        peak.setPeakCacheMissInputPriceFen(new BigDecimal("60"));
        peak.setPeakCacheHitInputPriceFen(new BigDecimal("15"));
        peak.setPeakOutputPriceFen(new BigDecimal("80"));
        return peak;
    }
}
