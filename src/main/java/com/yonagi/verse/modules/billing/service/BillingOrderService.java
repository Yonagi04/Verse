package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingCycle;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingMoneyConverter;
import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionSchedulePolicy;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderCreateReqDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderPageRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingProvidersRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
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
 * 支付订单查询与两阶段创单用例服务（严格遵守不在数据库事务内调用上游支付网关，支持单次支付与月付自动续费首单）。
 */
@Slf4j
@Service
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
    private final BillingSubscriptionTxService subscriptionTxService;
    private final Clock clock = Clock.system(SHANGHAI);

    @Autowired
    public BillingOrderService(BillingProperties properties,
                               BillingGatewayRegistry gatewayRegistry,
                               BillingOrderTxService txService,
                               BillingOrderMapper orderMapper,
                               BillingRefundMapper refundMapper,
                               TenantAccessPort tenantAccess,
                               StringRedisTemplate stringRedisTemplate,
                               RedissonClient redissonClient,
                               MeterRegistry meterRegistry,
                               BillingSubscriptionTxService subscriptionTxService) {
        this.properties = properties;
        this.gatewayRegistry = gatewayRegistry;
        this.txService = txService;
        this.orderMapper = orderMapper;
        this.refundMapper = refundMapper;
        this.tenantAccess = tenantAccess;
        this.stringRedisTemplate = stringRedisTemplate;
        this.redissonClient = redissonClient;
        this.meterRegistry = meterRegistry;
        this.subscriptionTxService = subscriptionTxService;
    }

    /** 兼容既有 9 参单测构造器。 */
    public BillingOrderService(BillingProperties properties,
                               BillingGatewayRegistry gatewayRegistry,
                               BillingOrderTxService txService,
                               BillingOrderMapper orderMapper,
                               BillingRefundMapper refundMapper,
                               TenantAccessPort tenantAccess,
                               StringRedisTemplate stringRedisTemplate,
                               RedissonClient redissonClient,
                               MeterRegistry meterRegistry) {
        this(properties, gatewayRegistry, txService, orderMapper, refundMapper, tenantAccess,
                stringRedisTemplate, redissonClient, meterRegistry, null);
    }

    /** 查询当前已启用的支付渠道列表及对应币种定价目录（含各渠道自动续费支持能力与首月 88 折展示价，不缓存）。 */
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
            boolean autoRenewSupported = gateway instanceof RecurringPaymentGateway recurring
                    && recurring.isAutoRenewEnabled();
            item.setAutoRenewSupported(autoRenewSupported);
            item.setAutoRenewSignMode(autoRenewSupported
                    ? ((RecurringPaymentGateway) gateway).autoRenewSignMode() : null);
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
     * 两阶段创建支付订单：TX-A 预占落库 INIT（及可选 PENDING_SIGN 订阅）→ 事务外调用支付渠道建收银/签约台 → TX-B CAS 推进 PENDING。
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
        boolean autoRenew = Boolean.TRUE.equals(request.getAutoRenew());
        if (orderType == null || targetPlan == null || targetPlan == TenantPlanTier.FREE
                || billingCycle == null || providerType == null || expectedPlanVersion == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
        }
        if (autoRenew && billingCycle != BillingCycle.MONTHLY) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_AUTO_RENEW_CYCLE_UNSUPPORTED);
        }

        PaymentGateway gateway = autoRenew
                ? gatewayRegistry.requireRecurringCheckoutGateway(providerType)
                : gatewayRegistry.requireCheckoutGateway(providerType);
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
                        request.getClientRequestId().trim(),
                        autoRenew));

        BillingOrderDO order = initResult.order();
        if (!initResult.newlyCreated()) {
            recordCreateMetric(providerType, "idempotent_replay");
            BillingRefundDO latestRefund = refundMapper.selectLatestByOrderNo(order.getOrderNo());
            return BillingOrderViewMapper.toDetail(order, latestRefund, true, LocalDateTime.now(clock));
        }

        if (autoRenew) {
            return completeAutoRenewCheckout(
                    (RecurringPaymentGateway) gateway, providerType, order, initResult, orderType, targetPlan);
        }
        return completeManualCheckout(gateway, providerType, order, orderType, targetPlan, billingCycle);
    }

    private BillingOrderDetailRespDTO completeManualCheckout(PaymentGateway gateway,
                                                             PaymentProviderType providerType,
                                                             BillingOrderDO order,
                                                             BillingOrderType orderType,
                                                             TenantPlanTier targetPlan,
                                                             BillingCycle billingCycle) {
        GatewayCheckoutCommand checkoutCommand = buildCheckoutCommand(order, orderType, targetPlan, billingCycle);
        GatewayCheckoutResult checkoutResult;
        try {
            checkoutResult = gateway.createCheckout(checkoutCommand);
        } catch (ClientException ex) {
            txService.markInitFailedTx(order.getOrderNo(), order.getVersion(), ex.getErrorCode());
            recordCreateMetric(providerType, "provider_rejected");
            throw ex;
        } catch (RuntimeException ex) {
            recordCreateMetric(providerType, "provider_unknown");
            log.warn("billing_order_checkout_unknown orderNo={} tenantId={} provider={} type={}",
                    order.getOrderNo(), order.getTenantId(), providerType.name(), ex.getClass().getSimpleName());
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

    private BillingOrderDetailRespDTO completeAutoRenewCheckout(RecurringPaymentGateway gateway,
                                                                PaymentProviderType providerType,
                                                                BillingOrderDO order,
                                                                BillingOrderTxService.CreateInitResult initResult,
                                                                BillingOrderType orderType,
                                                                TenantPlanTier targetPlan) {
        BillingSubscriptionDO sub = initResult.subscription();
        GatewaySubscriptionCheckoutCommand subCommand = buildSubscriptionCheckoutCommand(
                order, sub, initResult.reusableCustomerId(), orderType, targetPlan);
        GatewaySubscriptionCheckoutResult checkoutResult;
        try {
            checkoutResult = gateway.createSubscriptionCheckout(subCommand);
        } catch (ClientException ex) {
            txService.markInitFailedTx(order.getOrderNo(), order.getVersion(), ex.getErrorCode());
            if (subscriptionTxService != null && order.getSubscriptionNo() != null) {
                subscriptionTxService.markSignFailedIfPendingTx(
                        order.getSubscriptionNo(), BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED);
            }
            recordCreateMetric(providerType, "provider_rejected");
            throw ex;
        } catch (RuntimeException ex) {
            recordCreateMetric(providerType, "provider_unknown");
            log.warn("billing_sub_order_checkout_unknown orderNo={} subNo={} tenantId={} provider={} type={}",
                    order.getOrderNo(), order.getSubscriptionNo(), order.getTenantId(),
                    providerType.name(), ex.getClass().getSimpleName());
            if (ex instanceof ServerException serverEx) {
                throw serverEx;
            }
            throw new ServerException("创建自动续费签约会话异常，请稍后查看订单状态", ex,
                    BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        BillingOrderDO pending = txService.markPendingTx(
                order.getOrderNo(),
                order.getVersion(),
                checkoutResult.providerSessionId(),
                checkoutResult.checkoutType(),
                checkoutResult.checkoutPayload(),
                order.getExpiresAt());
        if (subscriptionTxService != null && sub != null) {
            subscriptionTxService.recordPendingCheckoutTx(
                    sub.getSubscriptionNo(), sub.getVersion(),
                    checkoutResult.providerCustomerId(), now.plusMinutes(2));
        }
        recordCreateMetric(providerType, "created_auto_renew");
        log.info("billing_auto_renew_order_created orderNo={} subNo={} tenantId={} operatorId={} provider={} "
                        + "targetPlan={} currency={} amountMinor={} originalAmountMinor={} discountCode={}",
                pending.getOrderNo(), pending.getSubscriptionNo(), pending.getTenantId(), pending.getOperatorId(),
                pending.getProvider(), pending.getTargetPlanTier(), pending.getCurrency(),
                pending.getAmountMinor(), pending.getOriginalAmountMinor(), pending.getDiscountCode());
        return BillingOrderViewMapper.toDetail(pending, true, now);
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
            long offsetLong = (long) (safePage - 1) * safeSize;
            if (offsetLong >= total) {
                items = List.of();
            } else {
                int offset = Math.toIntExact(offsetLong);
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

    /**
     * 供 OpenAPI 使用的无状态团队历史支付订单分页查询（严格分页校验、不依赖 currentTenantId、不返回 checkoutPayload）。
     */
    public BillingOrderPageRespDTO listOrdersForOpenApi(Long userId, Long tenantId, Integer page, Integer size) {
        int effectivePage = page == null ? 1 : page;
        int effectiveSize = size == null ? DEFAULT_PAGE_SIZE : size;
        PaginationPolicy.validate(effectivePage, effectiveSize, MAX_PAGE_SIZE, BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
        requireTeamAdminTenantForOpenApi(userId, tenantId);

        long total = orderMapper.countByTenant(tenantId);
        List<BillingOrderDetailRespDTO> items;
        if (total == 0L) {
            items = List.of();
        } else {
            long offsetLong = (long) (effectivePage - 1) * effectiveSize;
            if (offsetLong >= total) {
                items = List.of();
            } else {
                int offset = Math.toIntExact(offsetLong);
                LocalDateTime now = LocalDateTime.now(clock);
                List<BillingOrderDO> rows = orderMapper.selectPageByTenant(tenantId, offset, effectiveSize);
                Map<String, BillingRefundDO> refundMap = loadLatestRefundMap(rows);
                items = rows.stream()
                        .map(row -> BillingOrderViewMapper.toDetail(
                                row, refundMap.get(row.getOrderNo()), false, now))
                        .toList();
            }
        }
        BillingOrderPageRespDTO resp = new BillingOrderPageRespDTO();
        resp.setPage(effectivePage);
        resp.setSize(effectiveSize);
        resp.setTotal(total);
        resp.setItems(items);
        return resp;
    }

    /**
     * 供 OpenAPI 使用的无状态单笔支付订单只读详情（强制 {@code includeCheckoutPayload = false}，不暴露收银载荷）。
     */
    public BillingOrderDetailRespDTO getOrderDetailForOpenApi(Long userId, Long tenantId, String orderNo) {
        requireTeamAdminTenantForOpenApi(userId, tenantId);
        if (orderNo == null || orderNo.isBlank()) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND);
        }
        BillingOrderDO order = orderMapper.selectByOrderNoAndTenant(orderNo.trim(), tenantId);
        if (order == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND);
        }
        BillingRefundDO latestRefund = refundMapper.selectLatestByOrderNo(order.getOrderNo());
        return BillingOrderViewMapper.toDetail(order, latestRefund, false, LocalDateTime.now(clock));
    }

    private void requireTeamAdminTenantForOpenApi(Long userId, Long tenantId) {
        TenantAccessPort.TenantSnapshot tenant = tenantAccess.requireMember(userId, tenantId);
        tenantAccess.requireAdmin(userId, tenantId);
        if (TENANT_TYPE_PERSONAL.equals(tenant.type())) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND);
        }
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

    private GatewaySubscriptionCheckoutCommand buildSubscriptionCheckoutCommand(BillingOrderDO order,
                                                                                BillingSubscriptionDO sub,
                                                                                String reusableCustomerId,
                                                                                BillingOrderType orderType,
                                                                                TenantPlanTier targetPlan) {
        String returnBase = BillingProperties.normalizeHttpBaseUrl(
                properties.getReturnBaseUrl(), "verse.billing.return-base-url");
        String encodedOrderNo = URLEncoder.encode(order.getOrderNo(), StandardCharsets.UTF_8);
        String returnUrl = returnBase + "/billing/result?orderNo=" + encodedOrderNo + "&autoRenew=1";
        String cancelUrl = returnBase + "/billing/result?orderNo=" + encodedOrderNo + "&autoRenew=1&canceled=1";

        PaymentProviderType providerType = PaymentProviderType.fromCode(order.getProvider());
        String notifyUrl = null;
        if (providerType == PaymentProviderType.ALIPAY) {
            String notifyBase = BillingProperties.normalizeHttpBaseUrl(
                    properties.getNotifyBaseUrl(), "verse.billing.notify-base-url");
            notifyUrl = notifyBase + "/api/v1/billing/webhooks/" + providerType.pathKey();
        }
        boolean discounted = BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88.equals(order.getDiscountCode());
        long recurringMinor = order.getOriginalAmountMinor() != null
                ? order.getOriginalAmountMinor() : order.getAmountMinor();
        LocalDate signBaseDate = sub != null && sub.getCreateTime() != null
                ? sub.getCreateTime().toLocalDate()
                : (order.getCreateTime() != null ? order.getCreateTime().toLocalDate() : LocalDate.now(clock));
        LocalDate alipayExecuteDate = BillingSubscriptionSchedulePolicy.resolveAlipayInitialExecuteDate(signBaseDate);
        return new GatewaySubscriptionCheckoutCommand(
                order.getOrderNo(),
                sub != null ? sub.getSubscriptionNo() : order.getSubscriptionNo(),
                order.getTenantId(),
                order.getOperatorId(),
                reusableCustomerId,
                BillingPricingPolicy.buildAutoRenewOrderSubject(
                        BillingOrderSource.AUTO_RENEW_INITIAL, orderType, targetPlan, discounted),
                BillingCurrency.fromCode(order.getCurrency()),
                order.getAmountMinor(),
                recurringMinor,
                discounted,
                alipayExecuteDate,
                order.getExpiresAt(),
                returnUrl,
                cancelUrl,
                notifyUrl,
                "sub-checkout-" + order.getOrderNo());
    }

    private BillingProvidersRespDTO.TierPriceDTO toTierPriceDto(BillingPricingPolicy.PriceQuote quote) {
        BillingProvidersRespDTO.TierPriceDTO dto = new BillingProvidersRespDTO.TierPriceDTO();
        dto.setTier(quote.tier().name());
        dto.setMonthlyAmountMinor(quote.monthlyAmountMinor());
        dto.setYearlyAmountMinor(quote.yearlyAmountMinor());
        dto.setMonthlyDisplayAmount(BillingMoneyConverter.minorToMajorString(quote.monthlyAmountMinor()));
        dto.setYearlyDisplayAmount(BillingMoneyConverter.minorToMajorString(quote.yearlyAmountMinor()));
        dto.setFirstMonthAutoRenewAmountMinor(quote.firstMonthAutoRenewMinor());
        dto.setFirstMonthAutoRenewDisplayAmount(
                BillingMoneyConverter.minorToMajorString(quote.firstMonthAutoRenewMinor()));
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
            log.warn("billing_create_rate_limit_redis_degraded tenantId={} type={}",
                    tenantId, ex.getClass().getSimpleName());
        }
    }

    private <T> T runWithTenantCreateLock(Long tenantId, java.util.function.Supplier<T> action) {
        RLock lock;
        try {
            lock = redissonClient.getLock(RedisKeyConstant.BILLING_CREATE_LOCK_KEY + tenantId);
        } catch (RuntimeException ex) {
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
