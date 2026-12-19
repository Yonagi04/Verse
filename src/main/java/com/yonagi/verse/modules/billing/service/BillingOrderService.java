package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingCycle;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingMoneyConverter;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderCreateReqDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderPageRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingProvidersRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 支付订单查询与两阶段创单用例服务（严格遵守不在数据库事务内调用上游支付网关）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingOrderService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int MAX_PAGE_SIZE = 50;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final String TENANT_TYPE_PERSONAL = "PERSONAL";

    private final BillingProperties properties;
    private final BillingGatewayRegistry gatewayRegistry;
    private final BillingOrderTxService txService;
    private final BillingOrderMapper orderMapper;
    private final BillingRefundMapper refundMapper;
    private final TenantAccessPort tenantAccess;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedissonClient redissonClient;
    private final MeterRegistry meterRegistry;
    private final Clock clock = Clock.system(SHANGHAI);

    /** 查询当前已启用的支付渠道列表及对应币种定价目录（纯内存配置读取，不缓存）。 */
    public BillingProvidersRespDTO listProviders() {
        List<PaymentGateway> enabled = properties.isEnabled()
                ? gatewayRegistry.checkoutEnabledGateways()
                : List.of();

        List<BillingProvidersRespDTO.ProviderItemDTO> providerItems = new ArrayList<>();
        Set<BillingCurrency> currencies = new LinkedHashSet<>();
        for (PaymentGateway gateway : enabled) {
            BillingCurrency currency = gateway.currency();
            currencies.add(currency);
            BillingProvidersRespDTO.ProviderItemDTO item = new BillingProvidersRespDTO.ProviderItemDTO();
            item.setProvider(gateway.provider().name());
            item.setDisplayName(gateway.provider().displayName());
            item.setCurrency(currency.name());
            item.setCurrencySymbol(currency.symbol());
            item.setCheckoutType(gateway.checkoutType().name());
            providerItems.add(item);
        }

        List<BillingProvidersRespDTO.CurrencyPricingDTO> pricingCatalog = new ArrayList<>();
        for (BillingCurrency currency : currencies) {
            BillingProvidersRespDTO.CurrencyPricingDTO currencyDto = new BillingProvidersRespDTO.CurrencyPricingDTO();
            currencyDto.setCurrency(currency.name());
            currencyDto.setCurrencySymbol(currency.symbol());
            List<BillingProvidersRespDTO.TierPriceDTO> tierDtos = BillingPricingPolicy.catalogForCurrency(currency)
                    .stream()
                    .map(this::toTierPriceDto)
                    .toList();
            currencyDto.setTiers(tierDtos);
            pricingCatalog.add(currencyDto);
        }

        BillingProvidersRespDTO resp = new BillingProvidersRespDTO();
        resp.setEnabled(!providerItems.isEmpty());
        resp.setProviders(providerItems);
        resp.setPricingCatalog(pricingCatalog);
        return resp;
    }

    /**
     * 两阶段创建支付订单：TX-A 预占落库 INIT → 事务外调用支付渠道建收银台 → TX-B CAS 推进 PENDING。
     */
    public BillingOrderDetailRespDTO createOrder(UserContext actor, BillingOrderCreateReqDTO request) {
        if (!properties.isEnabled()) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_DISABLED);
        }
        Long tenantId = requireCurrentTenantId(actor);
        BillingOrderType orderType = BillingOrderType.fromCode(request.getOrderType());
        TenantPlanTier targetPlan = TenantPlanTier.fromCode(request.getTargetPlan());
        BillingCycle billingCycle = BillingCycle.fromCode(request.getBillingCycle());
        PaymentProviderType providerType = PaymentProviderType.fromCode(request.getProvider());
        Long expectedPlanVersion = parsePlanVersion(request.getExpectedPlanVersion());
        if (orderType == null || targetPlan == null || targetPlan == TenantPlanTier.FREE
                || billingCycle == null || providerType == null || expectedPlanVersion == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
        }

        PaymentGateway gateway = gatewayRegistry.requireCheckoutGateway(providerType);
        enforceCreateRateLimit(tenantId);

        BillingOrderTxService.CreateInitResult initResult = runWithTenantCreateLock(tenantId, () ->
                txService.createInitOrderTx(
                        actor,
                        tenantId,
                        orderType,
                        targetPlan,
                        billingCycle,
                        providerType,
                        gateway.currency(),
                        expectedPlanVersion,
                        request.getClientRequestId().trim()));

        BillingOrderDO order = initResult.order();
        if (!initResult.newlyCreated()) {
            recordCreateMetric(providerType, "idempotent_replay");
            BillingRefundDO latestRefund = refundMapper.selectLatestByOrderNo(order.getOrderNo());
            return BillingOrderViewMapper.toDetail(order, latestRefund, true, LocalDateTime.now(clock));
        }

        GatewayCheckoutCommand checkoutCommand = buildCheckoutCommand(order, orderType, targetPlan, billingCycle);
        GatewayCheckoutResult checkoutResult;
        try {
            checkoutResult = gateway.createCheckout(checkoutCommand);
        } catch (ClientException ex) {
            txService.markInitFailedTx(order.getOrderNo(), order.getVersion(), ex.getErrorCode());
            recordCreateMetric(providerType, "provider_rejected");
            throw ex;
        } catch (RuntimeException ex) {
            // 超时或结果未知时保留 INIT，由定时补偿任务先查单核实，绝不盲目放开新建第二笔单。
            recordCreateMetric(providerType, "provider_unknown");
            log.warn("billing_order_checkout_unknown orderNo={} tenantId={} provider={} type={}",
                    order.getOrderNo(), tenantId, providerType.name(), ex.getClass().getSimpleName());
            if (ex instanceof ServerException serverEx) {
                throw serverEx;
            }
            throw new ServerException("创建支付会话异常，请稍后查看订单状态", ex,
                    BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }

        BillingOrderDO pending = txService.markPendingTx(
                order.getOrderNo(),
                order.getVersion(),
                checkoutResult.providerSessionId(),
                checkoutResult.checkoutType(),
                checkoutResult.checkoutPayload(),
                order.getExpiresAt());
        recordCreateMetric(providerType, "created");
        log.info("billing_order_created orderNo={} tenantId={} operatorId={} provider={} orderType={} "
                        + "targetPlan={} billingCycle={} currency={} amountMinor={}",
                pending.getOrderNo(), pending.getTenantId(), pending.getOperatorId(), pending.getProvider(),
                pending.getOrderType(), pending.getTargetPlanTier(), pending.getBillingCycle(),
                pending.getCurrency(), pending.getAmountMinor());
        return BillingOrderViewMapper.toDetail(pending, true, LocalDateTime.now(clock));
    }

    /** 分页查询当前团队租户的历史支付订单（严格只读、不返回 checkoutPayload）。 */
    public BillingOrderPageRespDTO listOrders(UserContext actor, Integer page, Integer size) {
        Long tenantId = requireTeamAdminTenant(actor);
        int safePage = page == null || page < 1 ? 1 : page;
        int safeSize = size == null || size < 1 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        long total = orderMapper.countByTenant(tenantId);

        List<BillingOrderDetailRespDTO> items;
        if (total == 0L) {
            items = List.of();
        } else {
            int offset = Math.toIntExact((long) (safePage - 1) * safeSize);
            if (offset >= total) {
                items = List.of();
            } else {
                LocalDateTime now = LocalDateTime.now(clock);
                List<BillingOrderDO> rows = orderMapper.selectPageByTenant(tenantId, offset, safeSize);
                Map<String, BillingRefundDO> refundMap = loadLatestRefundMap(rows);
                items = rows.stream()
                        .map(row -> BillingOrderViewMapper.toDetail(
                                row, refundMap.get(row.getOrderNo()), false, now))
                        .toList();
            }
        }

        BillingOrderPageRespDTO resp = new BillingOrderPageRespDTO();
        resp.setPage(safePage);
        resp.setSize(safeSize);
        resp.setTotal(total);
        resp.setItems(items);
        return resp;
    }

    /** 查询单笔支付订单详情（严格只读、跨租户与不存在统一返 A002203）。 */
    public BillingOrderDetailRespDTO getOrderDetail(UserContext actor, String orderNo) {
        Long tenantId = requireTeamAdminTenant(actor);
        if (orderNo == null || orderNo.isBlank()) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND);
        }
        BillingOrderDO order = orderMapper.selectByOrderNoAndTenant(orderNo.trim(), tenantId);
        if (order == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND);
        }
        BillingRefundDO latestRefund = refundMapper.selectLatestByOrderNo(order.getOrderNo());
        return BillingOrderViewMapper.toDetail(order, latestRefund, true, LocalDateTime.now(clock));
    }

    private Map<String, BillingRefundDO> loadLatestRefundMap(List<BillingOrderDO> rows) {
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        List<String> orderNos = rows.stream().map(BillingOrderDO::getOrderNo).toList();
        List<BillingRefundDO> refunds = refundMapper.selectByOrderNos(orderNos);
        if (refunds == null || refunds.isEmpty()) {
            return Map.of();
        }
        // selectByOrderNos 按 id DESC 排序，putIfAbsent 确定性保留同单号最新一条退款摘要，杜绝键冲突。
        Map<String, BillingRefundDO> map = new HashMap<>(refunds.size());
        for (BillingRefundDO refund : refunds) {
            map.putIfAbsent(refund.getOrderNo(), refund);
        }
        return map;
    }

    private GatewayCheckoutCommand buildCheckoutCommand(BillingOrderDO order,
                                                        BillingOrderType orderType,
                                                        TenantPlanTier targetPlan,
                                                        BillingCycle billingCycle) {
        String returnBase = BillingProperties.normalizeHttpBaseUrl(
                properties.getReturnBaseUrl(), "verse.billing.return-base-url");
        String encodedOrderNo = URLEncoder.encode(order.getOrderNo(), StandardCharsets.UTF_8);
        String returnUrl = returnBase + "/billing/result?orderNo=" + encodedOrderNo;
        String cancelUrl = returnBase + "/billing/result?orderNo=" + encodedOrderNo + "&canceled=1";

        PaymentProviderType providerType = PaymentProviderType.fromCode(order.getProvider());
        String notifyUrl = null;
        if (providerType == PaymentProviderType.ALIPAY) {
            String notifyBase = BillingProperties.normalizeHttpBaseUrl(
                    properties.getNotifyBaseUrl(), "verse.billing.notify-base-url");
            notifyUrl = notifyBase + "/api/v1/billing/webhooks/" + providerType.pathKey();
        }
        return new GatewayCheckoutCommand(
                order.getOrderNo(),
                order.getTenantId(),
                BillingPricingPolicy.buildOrderSubject(orderType, targetPlan, billingCycle),
                BillingCurrency.fromCode(order.getCurrency()),
                order.getAmountMinor(),
                order.getExpiresAt(),
                returnUrl,
                cancelUrl,
                notifyUrl,
                order.getClientRequestId());
    }

    private BillingProvidersRespDTO.TierPriceDTO toTierPriceDto(BillingPricingPolicy.PriceQuote quote) {
        BillingProvidersRespDTO.TierPriceDTO dto = new BillingProvidersRespDTO.TierPriceDTO();
        dto.setTier(quote.tier().name());
        dto.setMonthlyAmountMinor(quote.monthlyAmountMinor());
        dto.setYearlyAmountMinor(quote.yearlyAmountMinor());
        dto.setMonthlyDisplayAmount(BillingMoneyConverter.minorToMajorString(quote.monthlyAmountMinor()));
        dto.setYearlyDisplayAmount(BillingMoneyConverter.minorToMajorString(quote.yearlyAmountMinor()));
        return dto;
    }

    private Long requireTeamAdminTenant(UserContext actor) {
        Long tenantId = requireCurrentTenantId(actor);
        TenantAccessPort.TenantSnapshot tenant = tenantAccess.requireContext(actor, tenantId);
        tenantAccess.requireAdmin(actor.getUserId(), tenantId);
        if (TENANT_TYPE_PERSONAL.equals(tenant.type())) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND);
        }
        return tenantId;
    }

    private Long requireCurrentTenantId(UserContext actor) {
        if (actor == null || actor.getUserId() == null || actor.getCurrentTenantId() == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
        }
        return actor.getCurrentTenantId();
    }

    private Long parsePlanVersion(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(raw.trim());
            return value >= 0L ? value : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private void enforceCreateRateLimit(Long tenantId) {
        int limit = Math.max(1, properties.getCreateStartsPerMinute());
        String key = RedisKeyConstant.BILLING_CREATE_RATE_LIMIT_KEY + tenantId;
        try {
            Long count = stringRedisTemplate.opsForValue().increment(key);
            if (count != null && count == 1L) {
                stringRedisTemplate.expire(key, Duration.ofMinutes(1));
            }
            if (count != null && count > limit) {
                throw new ClientException(BillingErrorCodeEnum.BILLING_RATE_LIMITED);
            }
        } catch (ClientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            // Redis 故障时平滑退化，强并发互斥由 DB uk_active_tenant 兜底（同租户最多 1 笔活跃单）。
            log.warn("billing_create_rate_limit_redis_degraded tenantId={} type={}",
                    tenantId, ex.getClass().getSimpleName());
        }
    }

    private <T> T runWithTenantCreateLock(Long tenantId, java.util.function.Supplier<T> action) {
        RLock lock;
        try {
            lock = redissonClient.getLock(RedisKeyConstant.BILLING_CREATE_LOCK_KEY + tenantId);
        } catch (RuntimeException ex) {
            // Redis 锁不可用时降级直走 DB uk_active_tenant 唯一约束保证强互斥。
            log.warn("billing_create_lock_redis_degraded tenantId={} type={}",
                    tenantId, ex.getClass().getSimpleName());
            return action.get();
        }
        boolean locked = false;
        try {
            boolean degraded = false;
            try {
                locked = lock.tryLock(2L, TimeUnit.SECONDS);
            } catch (RuntimeException ex) {
                // Redis 锁不可用时降级直走 DB uk_active_tenant 唯一约束保证强互斥。
                log.warn("billing_create_lock_redis_degraded tenantId={} type={}",
                        tenantId, ex.getClass().getSimpleName());
                degraded = true;
            }
            if (!locked && !degraded) {
                throw new ClientException(BillingErrorCodeEnum.BILLING_PENDING_ORDER_EXISTS);
            }
            return action.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        } finally {
            if (locked) {
                try {
                    // unlock 原子校验持锁线程，避免前置远程 isHeldByCurrentThread 异常逃逸 finally。
                    lock.unlock();
                } catch (RuntimeException ex) {
                    log.warn("billing_create_lock_unlock_failed tenantId={}", tenantId, ex);
                }
            }
        }
    }

    private void recordCreateMetric(PaymentProviderType provider, String outcome) {
        meterRegistry.counter("verse.billing.order.create.total",
                "provider", provider.name(),
                "outcome", outcome).increment();
    }
}
