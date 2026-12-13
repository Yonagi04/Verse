package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.cache.NoQueryAccess;

import com.yonagi.verse.common.cache.QueryCached;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.llm.infra.entity.LlmPricingPeakPeriodDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServicePricingDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmPricingPeakPeriodMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServicePricingMapper;
import com.yonagi.verse.modules.llm.api.PricingConfigReqDTO;
import com.yonagi.verse.modules.llm.api.PricingConfigRespDTO;
import com.yonagi.verse.modules.llm.api.PricingConfigurationPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import static com.yonagi.verse.common.cache.QueryCacheTtl.*;
import static com.yonagi.verse.common.constant.RedisKeyConstant.*;

@Service
@RequiredArgsConstructor
public class PricingConfigurationService implements PricingConfigurationPort {

    private static final int MAX_PRICE_INTEGER_DIGITS = 18;
    private static final int MAX_PRICE_SCALE = 12;
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);

    private final LlmServicePricingMapper pricingMapper;
    private final LlmPricingPeakPeriodMapper peakMapper;
    private final LlmServiceMapper serviceMapper;
    private final PricingResolver pricingResolver;

    @Transactional(rollbackFor = Exception.class)
    public void replace(Long userId, LlmServiceDO service, PricingConfigReqDTO config) {
        if (config == null) {
            return;
        }
        if (config.getEnabled() == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_PRICING_INCOMPLETE);
        }
        // 锁随事务持有到提交，避免同一服务产生多个 effective_to=NULL 的活动版本。
        serviceMapper.lockByServiceId(service.getTenantId(), service.getServiceId());
        LocalDateTime now = LocalDateTime.now(PricingResolver.SHANGHAI);
        LlmServicePricingDO old = active(service.getTenantId(), service.getServiceId());
        if (!Boolean.TRUE.equals(config.getEnabled())) {
            if (old != null) {
                old.setEffectiveTo(now);
                pricingMapper.updateById(old);
            }
            service.setActivePricingId(null);
            invalidateAfterCommit(service.getServiceId());
            return;
        }
        validate(config);
        if (old != null) {
            old.setEffectiveTo(now);
            pricingMapper.updateById(old);
        }
        LlmServicePricingDO created = new LlmServicePricingDO();
        created.setPricingId(SnowflakeIdUtil.nextId());
        created.setTenantId(service.getTenantId());
        created.setServiceId(service.getServiceId());
        created.setBillingMode(config.getBillingMode().toUpperCase(Locale.ROOT));
        created.setCurrency("CNY");
        created.setEffectiveFrom(now);
        created.setCreatedBy(userId);
        if (BillingMode.TOKEN.name().equals(created.getBillingMode())) {
            created.setBaseCacheMissInputPriceFen(config.getBaseTokenPrices().getCacheMissInputPriceFen());
            created.setBaseCacheHitInputPriceFen(config.getBaseTokenPrices().getCacheHitInputPriceFen());
            created.setBaseOutputPriceFen(config.getBaseTokenPrices().getOutputPriceFen());
        } else {
            created.setBaseRequestPriceFen(config.getBaseRequestPriceFen());
        }
        pricingMapper.insert(created);
        for (PricingConfigReqDTO.PeakPeriodReqDTO rule : safeRules(config)) {
            LlmPricingPeakPeriodDO period = new LlmPricingPeakPeriodDO();
            period.setPeriodId(SnowflakeIdUtil.nextId());
            period.setPricingId(created.getPricingId());
            period.setWeekdayMask(toMask(rule.getWeekdays()));
            period.setStartMinute(toMinute(rule.getStartTime()));
            period.setEndMinute(toMinute(rule.getEndTime()));
            if (BillingMode.TOKEN.name().equals(created.getBillingMode())) {
                period.setPeakCacheMissInputPriceFen(rule.getTokenPrices().getCacheMissInputPriceFen());
                period.setPeakCacheHitInputPriceFen(rule.getTokenPrices().getCacheHitInputPriceFen());
                period.setPeakOutputPriceFen(rule.getTokenPrices().getOutputPriceFen());
            } else {
                period.setPeakRequestPriceFen(rule.getRequestPriceFen());
            }
            peakMapper.insert(period);
        }
        service.setActivePricingId(created.getPricingId());
        invalidateAfterCommit(service.getServiceId());
    }

    @QueryCached(keyPrefix = LLM_SERVICE_PRICING_KEY, seconds = HOURS_4, access = NoQueryAccess.class,
            tables = {"t_llm_service_pricing", "t_llm_pricing_peak_period"})
    public PricingConfigRespDTO current(Long serviceId) {
        LlmServicePricingDO pricing = pricingMapper.selectOne(Wrappers.lambdaQuery(LlmServicePricingDO.class)
                .eq(LlmServicePricingDO::getServiceId, serviceId).isNull(LlmServicePricingDO::getEffectiveTo)
                .orderByDesc(LlmServicePricingDO::getEffectiveFrom).last("LIMIT 1"));
        PricingConfigRespDTO result = new PricingConfigRespDTO();
        if (pricing == null) {
            result.setEnabled(false);
            return result;
        }
        result.setEnabled(true);
        result.setPricingId(pricing.getPricingId());
        result.setBillingMode(pricing.getBillingMode());
        result.setCurrency(pricing.getCurrency());
        if (BillingMode.TOKEN.name().equals(pricing.getBillingMode())) {
            PricingConfigRespDTO.TokenPrices prices = new PricingConfigRespDTO.TokenPrices();
            prices.setCacheMissInputPriceFen(pricing.getBaseCacheMissInputPriceFen());
            prices.setCacheHitInputPriceFen(pricing.getBaseCacheHitInputPriceFen());
            prices.setOutputPriceFen(pricing.getBaseOutputPriceFen());
            result.setBaseTokenPrices(prices);
        } else {
            result.setBaseRequestPriceFen(pricing.getBaseRequestPriceFen());
        }
        result.setPeakPeriods(peakMapper.selectList(Wrappers.lambdaQuery(LlmPricingPeakPeriodDO.class)
                        .eq(LlmPricingPeakPeriodDO::getPricingId, pricing.getPricingId()))
                .stream()
                .map(period -> toResponse(period, pricing))
                .toList());
        return result;
    }

    private PricingConfigRespDTO.PeakPeriod toResponse(LlmPricingPeakPeriodDO p, LlmServicePricingDO pricing) {
        PricingConfigRespDTO.PeakPeriod value = new PricingConfigRespDTO.PeakPeriod();
        value.setPeriodId(p.getPeriodId());
        value.setWeekdays(fromMask(p.getWeekdayMask()));
        value.setStartTime(toTime(p.getStartMinute()));
        value.setEndTime(toTime(p.getEndMinute()));
        if (BillingMode.TOKEN.name().equals(pricing.getBillingMode())) {
            PricingConfigRespDTO.TokenPrices prices = new PricingConfigRespDTO.TokenPrices();
            prices.setCacheMissInputPriceFen(p.getPeakCacheMissInputPriceFen());
            prices.setCacheHitInputPriceFen(p.getPeakCacheHitInputPriceFen());
            prices.setOutputPriceFen(p.getPeakOutputPriceFen());
            value.setTokenPrices(prices);
        } else {
            value.setRequestPriceFen(p.getPeakRequestPriceFen());
        }
        return value;
    }

    /**
     * 判断请求中的分时段定价规则是否完全属于当前生效版本已有的存量规则（用于降级后的差量软超限校验）。
     *
     * <p>直接读取主库当前有效定价版本与时段行，不读取查询缓存；允许保留存量时段或移除部分时段，
     * 新增、修改时段或切换计费模式均返回 {@code false}。</p>
     */
    public boolean preservesExistingPeakPeriods(Long tenantId, Long serviceId, PricingConfigReqDTO requested) {
        if (requested == null || !Boolean.TRUE.equals(requested.getEnabled())) {
            return true;
        }
        List<PricingConfigReqDTO.PeakPeriodReqDTO> rules = safeRules(requested);
        if (rules.isEmpty()) {
            return true;
        }
        LlmServicePricingDO current = active(tenantId, serviceId);
        if (current == null || requested.getBillingMode() == null) {
            return false;
        }
        String requestedMode = requested.getBillingMode().trim().toUpperCase(Locale.ROOT);
        if (!requestedMode.equals(current.getBillingMode())) {
            return false;
        }
        List<LlmPricingPeakPeriodDO> existingRows = peakMapper.selectList(
                Wrappers.lambdaQuery(LlmPricingPeakPeriodDO.class)
                        .eq(LlmPricingPeakPeriodDO::getPricingId, current.getPricingId()));
        if (existingRows == null || existingRows.isEmpty()) {
            return false;
        }
        Set<CanonicalPeakPeriod> existingSet = new HashSet<>();
        for (LlmPricingPeakPeriodDO row : existingRows) {
            existingSet.add(CanonicalPeakPeriod.fromEntity(row, current.getBillingMode()));
        }
        for (PricingConfigReqDTO.PeakPeriodReqDTO rule : rules) {
            CanonicalPeakPeriod candidate = toCanonicalPeakPeriod(rule, requestedMode);
            if (candidate == null || !existingSet.contains(candidate)) {
                return false;
            }
        }
        return true;
    }

    /** 主库当前价格资格，不使用模型详情/定价查询缓存。零价格仍有效。 */
    public boolean eligible(Long tenantId, Long serviceId) {
        LlmServicePricingDO row = pricingMapper.selectOne(Wrappers.lambdaQuery(LlmServicePricingDO.class)
                .eq(LlmServicePricingDO::getTenantId, tenantId).eq(LlmServicePricingDO::getServiceId, serviceId)
                .isNull(LlmServicePricingDO::getEffectiveTo).orderByDesc(LlmServicePricingDO::getEffectiveFrom).last("LIMIT 1 FOR SHARE"));
        return eligible(row);
    }
    /** 当前页价格资格一次主库查询；不读取详情缓存。 */
    public java.util.Set<Long> eligibleBatch(Long tenantId, List<Long> ids) {
        return pricingMapper.selectList(Wrappers.lambdaQuery(LlmServicePricingDO.class)
                .eq(LlmServicePricingDO::getTenantId, tenantId).in(LlmServicePricingDO::getServiceId, ids)
                .isNull(LlmServicePricingDO::getEffectiveTo).last("FOR SHARE")).stream()
                .filter(PricingConfigurationService::eligible).map(LlmServicePricingDO::getServiceId)
                .collect(java.util.stream.Collectors.toSet());
    }
    private static boolean eligible(LlmServicePricingDO row) {
        if (row == null || !"CNY".equals(row.getCurrency()) || row.getBaseCacheHitInputPriceFen() != null && row.getBaseCacheHitInputPriceFen().signum() < 0) return false;
        return "REQUEST".equals(row.getBillingMode()) ? row.getBaseRequestPriceFen() != null && row.getBaseRequestPriceFen().signum() >= 0
                : "TOKEN".equals(row.getBillingMode()) && row.getBaseCacheMissInputPriceFen() != null
                && row.getBaseOutputPriceFen() != null && row.getBaseCacheMissInputPriceFen().signum() >= 0
                && row.getBaseOutputPriceFen().signum() >= 0;
    }

    public void validate(PricingConfigReqDTO config) {
        if (!Boolean.TRUE.equals(config.getEnabled()) || config.getBillingMode() == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_PRICING_INCOMPLETE);
        }
        BillingMode mode;
        try {
            mode = BillingMode.valueOf(config.getBillingMode().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_PRICING_INCOMPLETE);
        }
        if (mode == BillingMode.TOKEN) {
            if (config.getBaseTokenPrices() == null || config.getBaseRequestPriceFen() != null
                    || config.getBaseTokenPrices().getCacheMissInputPriceFen() == null
                    || config.getBaseTokenPrices().getOutputPriceFen() == null) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_PRICING_INCOMPLETE);
            }
            prices(config.getBaseTokenPrices().getCacheMissInputPriceFen(),
                    config.getBaseTokenPrices().getCacheHitInputPriceFen(),
                    config.getBaseTokenPrices().getOutputPriceFen());
        } else {
            if (config.getBaseTokenPrices() != null || config.getBaseRequestPriceFen() == null) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_PRICING_INCOMPLETE);
            }
            price(config.getBaseRequestPriceFen());
        }
        validateRules(mode, safeRules(config));
    }

    private void validateRules(BillingMode mode, List<PricingConfigReqDTO.PeakPeriodReqDTO> rules) {
        List<int[]>[] perDay = new List[7];
        for (int i = 0; i < 7; i++) perDay[i] = new ArrayList<>();
        for (PricingConfigReqDTO.PeakPeriodReqDTO rule : rules) {
            int start = toMinute(rule.getStartTime()), end = toMinute(rule.getEndTime());
            if (start >= end || rule.getWeekdays() == null || rule.getWeekdays().isEmpty()) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_PEAK_PERIOD_INVALID);
            }
            if (mode == BillingMode.TOKEN) {
                if (rule.getTokenPrices() == null || rule.getRequestPriceFen() != null
                        || rule.getTokenPrices().getCacheMissInputPriceFen() == null
                        || rule.getTokenPrices().getOutputPriceFen() == null) {
                    throw new ClientException(LlmManageErrorCodeEnum.LLM_PRICING_INCOMPLETE);
                }
                prices(rule.getTokenPrices().getCacheMissInputPriceFen(),
                        rule.getTokenPrices().getCacheHitInputPriceFen(),
                        rule.getTokenPrices().getOutputPriceFen());
            } else {
                if (rule.getTokenPrices() != null || rule.getRequestPriceFen() == null) {
                    throw new ClientException(LlmManageErrorCodeEnum.LLM_PRICING_INCOMPLETE);
                }
                price(rule.getRequestPriceFen());
            }
            for (Integer day : rule.getWeekdays()) {
                if (day == null || day < 1 || day > 7) {
                    throw new ClientException(LlmManageErrorCodeEnum.LLM_PEAK_PERIOD_INVALID);
                }
                perDay[day - 1].add(new int[]{start, end});
            }
        }
        for (List<int[]> values : perDay) {
            values.sort(Comparator.comparingInt(v -> v[0]));
            for (int i = 1; i < values.size(); i++) {
                if (values.get(i)[0] < values.get(i - 1)[1]) {
                    throw new ClientException(LlmManageErrorCodeEnum.LLM_PEAK_PERIOD_INVALID);
                }
            }
        }
    }

    private void prices(BigDecimal miss, BigDecimal hit, BigDecimal output) {
        price(miss);
        if (hit != null) {
            // 缓存命中允许免费；未配置时由解析器回退到未命中单价。
            price(hit);
        }
        price(output);
    }

    private void price(BigDecimal value) {
        // 显式零价格代表免费计费，与未启用计费（无价格版本）语义不同。
        if (value == null || value.signum() < 0) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_PRICE_INVALID);
        }
        BigDecimal normalized = value.stripTrailingZeros();
        int integerDigits = Math.max(normalized.precision() - normalized.scale(), 0);
        if (normalized.scale() > MAX_PRICE_SCALE || integerDigits > MAX_PRICE_INTEGER_DIGITS) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_PRICE_INVALID);
        }
    }

    private void invalidateAfterCommit(Long serviceId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            pricingResolver.invalidateCurrent(serviceId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                pricingResolver.invalidateCurrent(serviceId);
            }
        });
    }

    private LlmServicePricingDO active(Long tenantId, Long serviceId) {
        return pricingMapper.selectOne(Wrappers.lambdaQuery(LlmServicePricingDO.class)
                .eq(LlmServicePricingDO::getTenantId, tenantId)
                .eq(LlmServicePricingDO::getServiceId, serviceId)
                .isNull(LlmServicePricingDO::getEffectiveTo)
                .orderByDesc(LlmServicePricingDO::getEffectiveFrom)
                .last("LIMIT 1"));
    }

    private List<PricingConfigReqDTO.PeakPeriodReqDTO> safeRules(PricingConfigReqDTO config) {
        return config.getPeakPeriods() == null ? List.of() : config.getPeakPeriods();
    }

    private int toMask(List<Integer> days) {
        int result = 0;
        for (Integer day : days) {
            result |= 1 << (day - 1);
        }
        return result;
    }

    private List<Integer> fromMask(int mask) {
        List<Integer> days = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            if ((mask & (1 << i)) != 0) {
                days.add(i + 1);
            }
        }
        return days;
    }

    private int toMinute(String value) {
        if ("24:00".equals(value)) {
            return 24 * 60;
        }
        try {
            if (value == null || value.length() != 5) {
                throw new DateTimeParseException("时间格式非法", String.valueOf(value), 0);
            }
            LocalTime time = LocalTime.parse(value, TIME_FORMATTER);
            return time.getHour() * 60 + time.getMinute();
        } catch (DateTimeParseException ex) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_PEAK_PERIOD_INVALID);
        }
    }

    private String toTime(int minute) {
        return String.format("%02d:%02d", minute / 60, minute % 60);
    }

    private CanonicalPeakPeriod toCanonicalPeakPeriod(PricingConfigReqDTO.PeakPeriodReqDTO rule, String mode) {
        if (rule == null || rule.getWeekdays() == null || rule.getWeekdays().isEmpty()) {
            return null;
        }
        int mask = 0;
        for (Integer day : rule.getWeekdays()) {
            if (day == null || day < 1 || day > 7) {
                return null;
            }
            mask |= 1 << (day - 1);
        }
        int start;
        int end;
        try {
            start = toMinute(rule.getStartTime());
            end = toMinute(rule.getEndTime());
        } catch (ClientException ignored) {
            return null;
        }
        if (start >= end) {
            return null;
        }
        if (BillingMode.TOKEN.name().equals(mode)) {
            if (rule.getTokenPrices() == null || rule.getRequestPriceFen() != null) {
                return null;
            }
            return new CanonicalPeakPeriod(
                    mask, start, end,
                    normalizeDecimal(rule.getTokenPrices().getCacheMissInputPriceFen()),
                    normalizeDecimal(rule.getTokenPrices().getCacheHitInputPriceFen()),
                    normalizeDecimal(rule.getTokenPrices().getOutputPriceFen()),
                    null);
        }
        if (rule.getTokenPrices() != null) {
            return null;
        }
        return new CanonicalPeakPeriod(mask, start, end, null, null, null, normalizeDecimal(rule.getRequestPriceFen()));
    }

    private static BigDecimal normalizeDecimal(BigDecimal value) {
        if (value == null) {
            return null;
        }
        return value.compareTo(BigDecimal.ZERO) == 0 ? BigDecimal.ZERO : value.stripTrailingZeros();
    }

    private record CanonicalPeakPeriod(
            int weekdayMask,
            int startMinute,
            int endMinute,
            BigDecimal cacheMissInputPriceFen,
            BigDecimal cacheHitInputPriceFen,
            BigDecimal outputPriceFen,
            BigDecimal requestPriceFen) {

        private static CanonicalPeakPeriod fromEntity(LlmPricingPeakPeriodDO row, String mode) {
            if (BillingMode.TOKEN.name().equals(mode)) {
                return new CanonicalPeakPeriod(
                        Objects.requireNonNullElse(row.getWeekdayMask(), 0),
                        Objects.requireNonNullElse(row.getStartMinute(), 0),
                        Objects.requireNonNullElse(row.getEndMinute(), 0),
                        normalizeDecimal(row.getPeakCacheMissInputPriceFen()),
                        normalizeDecimal(row.getPeakCacheHitInputPriceFen()),
                        normalizeDecimal(row.getPeakOutputPriceFen()),
                        null);
            }
            return new CanonicalPeakPeriod(
                    Objects.requireNonNullElse(row.getWeekdayMask(), 0),
                    Objects.requireNonNullElse(row.getStartMinute(), 0),
                    Objects.requireNonNullElse(row.getEndMinute(), 0),
                    null, null, null,
                    normalizeDecimal(row.getPeakRequestPriceFen()));
        }
    }
}
