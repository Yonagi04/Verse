package com.yonagi.verse.modules.llm.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.infra.entity.LlmPricingPeakPeriodDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServicePricingDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmPricingPeakPeriodMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServicePricingMapper;
import com.yonagi.verse.modules.llm.api.PricingConfigReqDTO;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PricingConfigurationServiceTest {

    private LlmServicePricingMapper pricingMapper;
    private LlmPricingPeakPeriodMapper peakMapper;
    private PricingConfigurationService service;

    @BeforeAll
    static void initTableInfo() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "pricing-test"), LlmServicePricingDO.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "pricing-test"), LlmPricingPeakPeriodDO.class);
    }

    @BeforeEach
    void setUp() {
        pricingMapper = mock(LlmServicePricingMapper.class);
        peakMapper = mock(LlmPricingPeakPeriodMapper.class);
        service = new PricingConfigurationService(
                pricingMapper,
                peakMapper,
                mock(LlmServiceMapper.class),
                mock(PricingResolver.class)
        );
    }

    @Test
    void tokenRequiredPricesMayBeZero() {
        PricingConfigReqDTO config = tokenConfig("0", null, "0");

        assertDoesNotThrow(() -> service.validate(config));
    }

    @Test
    void cacheHitPriceMayBeZeroOrAbsent() {
        assertDoesNotThrow(() -> service.validate(tokenConfig("1", "0", "1")));
        assertDoesNotThrow(() -> service.validate(tokenConfig("1", null, "1")));
    }

    @Test
    void requestPriceMayBeZero() {
        PricingConfigReqDTO config = new PricingConfigReqDTO();
        config.setEnabled(true);
        config.setBillingMode("REQUEST");
        config.setBaseRequestPriceFen(BigDecimal.ZERO);

        assertDoesNotThrow(() -> service.validate(config));
    }

    @Test
    void peakRequiredPricesMayBeZero() {
        PricingConfigReqDTO config = tokenConfig("1", null, "1");
        PricingConfigReqDTO.PeakPeriodReqDTO period = tokenPeriod("09:00", "18:00");
        period.setTokenPrices(tokenPrices("0", null, "0"));
        config.setPeakPeriods(List.of(period));

        assertDoesNotThrow(() -> service.validate(config));
    }

    @Test
    void negativePriceIsRejected() {
        PricingConfigReqDTO config = tokenConfig("-0.01", null, "1");

        assertThrows(ClientException.class, () -> service.validate(config));
    }

    @Test
    void scientificNotationCannotBypassIntegerDigitLimit() {
        PricingConfigReqDTO config = tokenConfig("1E+29", null, "1");

        assertThrows(ClientException.class, () -> service.validate(config));
    }

    @Test
    void rejectsInvalidClockTime() {
        PricingConfigReqDTO config = tokenConfig("1", null, "1");
        PricingConfigReqDTO.PeakPeriodReqDTO period = tokenPeriod("12:99", "13:00");
        config.setPeakPeriods(List.of(period));

        assertThrows(ClientException.class, () -> service.validate(config));
    }

    @Test
    void acceptsEndOfDayAsPeriodEnd() {
        PricingConfigReqDTO config = tokenConfig("1", null, "1");
        config.setPeakPeriods(List.of(tokenPeriod("23:00", "24:00")));

        assertDoesNotThrow(() -> service.validate(config));
    }

    @Test
    void preservesExistingPeakPeriodsAllowsUnchangedOrReducedAndRejectsModifications() {
        LlmServicePricingDO active = new LlmServicePricingDO();
        active.setPricingId(500L);
        active.setBillingMode("TOKEN");
        LlmPricingPeakPeriodDO existing = new LlmPricingPeakPeriodDO();
        existing.setPricingId(500L);
        existing.setWeekdayMask((1 << 0) | (1 << 4)); // 周一、周五
        existing.setStartMinute(9 * 60);
        existing.setEndMinute(18 * 60);
        existing.setPeakCacheMissInputPriceFen(new BigDecimal("12.500"));
        existing.setPeakCacheHitInputPriceFen(new BigDecimal("0.00"));
        existing.setPeakOutputPriceFen(new BigDecimal("25.0"));
        when(pricingMapper.selectOne(any())).thenReturn(active);
        when(peakMapper.selectList(any())).thenReturn(List.of(existing));

        // 星期顺序与小数尾零不同但语义完全一致 -> 视为保留存量规则，允许通过
        PricingConfigReqDTO unchanged = tokenConfig("5", null, "10");
        PricingConfigReqDTO.PeakPeriodReqDTO sameRule = tokenPeriod("09:00", "18:00");
        sameRule.setWeekdays(List.of(5, 1));
        sameRule.setTokenPrices(tokenPrices("12.5", "0", "25.00"));
        unchanged.setPeakPeriods(List.of(sameRule));
        assertTrue(service.preservesExistingPeakPeriods(20L, 30L, unchanged));

        // 清空或关闭计费 -> 始终允许
        PricingConfigReqDTO cleared = tokenConfig("5", null, "10");
        cleared.setPeakPeriods(List.of());
        assertTrue(service.preservesExistingPeakPeriods(20L, 30L, cleared));

        // 修改高峰单价 -> 拒绝
        PricingConfigReqDTO modified = tokenConfig("5", null, "10");
        PricingConfigReqDTO.PeakPeriodReqDTO changedPrice = tokenPeriod("09:00", "18:00");
        changedPrice.setWeekdays(List.of(1, 5));
        changedPrice.setTokenPrices(tokenPrices("13.0", "0", "25.0"));
        modified.setPeakPeriods(List.of(changedPrice));
        assertFalse(service.preservesExistingPeakPeriods(20L, 30L, modified));

        // 切换计费模式复用高峰规则 -> 拒绝
        PricingConfigReqDTO switchedMode = new PricingConfigReqDTO();
        switchedMode.setEnabled(true);
        switchedMode.setBillingMode("REQUEST");
        PricingConfigReqDTO.PeakPeriodReqDTO requestRule = new PricingConfigReqDTO.PeakPeriodReqDTO();
        requestRule.setWeekdays(List.of(1, 5));
        requestRule.setStartTime("09:00");
        requestRule.setEndTime("18:00");
        requestRule.setRequestPriceFen(new BigDecimal("10"));
        switchedMode.setPeakPeriods(List.of(requestRule));
        assertFalse(service.preservesExistingPeakPeriods(20L, 30L, switchedMode));

        // 边界覆盖：null/未开启/空时段/无当前定价/REQUEST 匹配/非法星期或时段/TOKEN 携带 requestPrice
        assertTrue(service.preservesExistingPeakPeriods(20L, 30L, null));
        PricingConfigReqDTO disabled = new PricingConfigReqDTO();
        disabled.setEnabled(false);
        assertTrue(service.preservesExistingPeakPeriods(20L, 30L, disabled));
        assertTrue(service.preservesExistingPeakPeriods(20L, 30L, tokenConfig("1", null, "1")));

        LlmServicePricingDO reqActive = new LlmServicePricingDO();
        reqActive.setPricingId(502L);
        reqActive.setBillingMode("REQUEST");
        LlmPricingPeakPeriodDO reqExisting = new LlmPricingPeakPeriodDO();
        reqExisting.setWeekdayMask((1 << 0) | (1 << 4));
        reqExisting.setStartMinute(540);
        reqExisting.setEndMinute(1080);
        reqExisting.setPeakRequestPriceFen(new BigDecimal("10.00"));
        when(pricingMapper.selectOne(any())).thenReturn(reqActive);
        when(peakMapper.selectList(any())).thenReturn(List.of(reqExisting));
        assertTrue(service.preservesExistingPeakPeriods(20L, 30L, switchedMode));

        // 非法星期、起止倒置、无效时间格式、REQUEST 模式误传 tokenPrices、空存量行均返回 false
        PricingConfigReqDTO badRule = new PricingConfigReqDTO();
        badRule.setEnabled(true);
        badRule.setBillingMode("REQUEST");
        PricingConfigReqDTO.PeakPeriodReqDTO invalidDay = new PricingConfigReqDTO.PeakPeriodReqDTO();
        invalidDay.setWeekdays(List.of(8));
        invalidDay.setStartTime("09:00");
        invalidDay.setEndTime("18:00");
        badRule.setPeakPeriods(List.of(invalidDay));
        assertFalse(service.preservesExistingPeakPeriods(20L, 30L, badRule));

        invalidDay.setWeekdays(List.of(1));
        invalidDay.setStartTime("18:00");
        invalidDay.setEndTime("09:00");
        assertFalse(service.preservesExistingPeakPeriods(20L, 30L, badRule));

        invalidDay.setStartTime("bad");
        invalidDay.setEndTime("18:00");
        assertFalse(service.preservesExistingPeakPeriods(20L, 30L, badRule));

        invalidDay.setStartTime("09:00");
        invalidDay.setTokenPrices(tokenPrices("1", null, "1"));
        assertFalse(service.preservesExistingPeakPeriods(20L, 30L, badRule));

        when(peakMapper.selectList(any())).thenReturn(List.of());
        assertFalse(service.preservesExistingPeakPeriods(20L, 30L, switchedMode));

        when(pricingMapper.selectOne(any())).thenReturn(null);
        assertFalse(service.preservesExistingPeakPeriods(20L, 30L, switchedMode));
    }

    private PricingConfigReqDTO tokenConfig(String missPrice, String hitPrice, String outputPrice) {
        PricingConfigReqDTO.TokenPricesReqDTO prices = tokenPrices(missPrice, hitPrice, outputPrice);
        PricingConfigReqDTO config = new PricingConfigReqDTO();
        config.setEnabled(true);
        config.setBillingMode("TOKEN");
        config.setBaseTokenPrices(prices);
        return config;
    }

    private PricingConfigReqDTO.PeakPeriodReqDTO tokenPeriod(String start, String end) {
        PricingConfigReqDTO.PeakPeriodReqDTO period = new PricingConfigReqDTO.PeakPeriodReqDTO();
        period.setWeekdays(List.of(1));
        period.setStartTime(start);
        period.setEndTime(end);
        period.setTokenPrices(tokenPrices("1", null, "1"));
        return period;
    }

    private PricingConfigReqDTO.TokenPricesReqDTO tokenPrices(String missPrice, String hitPrice,
                                                               String outputPrice) {
        PricingConfigReqDTO.TokenPricesReqDTO prices = new PricingConfigReqDTO.TokenPricesReqDTO();
        prices.setCacheMissInputPriceFen(new BigDecimal(missPrice));
        prices.setCacheHitInputPriceFen(hitPrice == null ? null : new BigDecimal(hitPrice));
        prices.setOutputPriceFen(new BigDecimal(outputPrice));
        return prices;
    }
}
