package com.yonagi.verse.modules.billing.infra.provider;

import com.alibaba.fastjson2.JSON;
import com.stripe.Stripe;
import com.stripe.StripeClient;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.CardException;
import com.stripe.exception.IdempotencyException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.RateLimitException;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.exception.StripeException;
import com.stripe.model.Coupon;
import com.stripe.model.Customer;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.Refund;
import com.stripe.model.StripeCollection;
import com.stripe.model.StripeError;
import com.stripe.model.StripeObject;
import com.stripe.model.Subscription;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.net.Webhook;
import com.stripe.param.CouponCreateParams;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.InvoicePayParams;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.RefundListParams;
import com.stripe.param.SubscriptionCancelParams;
import com.stripe.param.SubscriptionUpdateParams;
import com.stripe.param.checkout.SessionCreateParams;
import com.stripe.param.checkout.SessionRetrieveParams;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingRemoteUnbindMode;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayAgreementQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCloseOutcome;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayInvoiceQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundQueryCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionWebhookData;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAck;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import com.yonagi.verse.modules.billing.domain.gateway.WebhookVerificationException;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Stripe Checkout 与 Native Subscriptions 支付适配器（纯配置驱动、线程安全实例级 {@link StripeClient}，代码层零环境感知）。
 */
@Slf4j
@Component
public class StripePaymentGateway implements RecurringPaymentGateway {

    public static final String SIGN_MODE_CHECKOUT_SUBSCRIPTION = "CHECKOUT_SUBSCRIPTION";

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String CONTENT_TYPE_JSON = "application/json;charset=UTF-8";
    private static final String HEADER_SIGNATURE = "stripe-signature";
    private static final long MIN_STRIPE_EXPIRY_MINUTES = 33L;
    private static final BigDecimal FIRST_MONTH_DISCOUNT_PERCENT = BigDecimal.valueOf(12);
    private static final Set<String> KNOWN_STRIPE_EVENTS = Set.of(
            "checkout.session.completed",
            "checkout.session.async_payment_succeeded",
            "checkout.session.expired",
            "checkout.session.async_payment_failed",
            "invoice.paid",
            "invoice.payment_failed",
            "customer.subscription.updated",
            "customer.subscription.deleted");

    private final BillingProperties properties;
    private volatile StripeClient cachedClient;
    private volatile String verifiedCouponId;

    @Autowired
    public StripePaymentGateway(BillingProperties properties) {
        this.properties = properties;
        validateProxyIfPresent();
    }

    /** 单测注入替身客户端用构造器。 */
    StripePaymentGateway(BillingProperties properties, StripeClient clientOverride) {
        this.properties = properties;
        this.cachedClient = clientOverride;
        validateProxyIfPresent();
    }

    @Override
    public PaymentProviderType provider() {
        return PaymentProviderType.STRIPE;
    }

    @Override
    public BillingCurrency currency() {
        BillingCurrency parsed = BillingCurrency.fromCode(properties.getProviders().getStripe().getCurrency());
        return parsed == null ? BillingCurrency.USD : parsed;
    }

    @Override
    public CheckoutType checkoutType() {
        return CheckoutType.REDIRECT_URL;
    }

    @Override
    public boolean isCheckoutEnabled() {
        return properties.isEnabled()
                && properties.getProviders().getStripe().isEnabled()
                && isSettlementConfigured();
    }

    @Override
    public boolean isSettlementConfigured() {
        BillingProperties.Stripe cfg = properties.getProviders().getStripe();
        return hasText(cfg.getApiBaseUrl())
                && hasText(cfg.getApiKey())
                && hasText(cfg.getWebhookSecret());
    }

    @Override
    public boolean isAutoRenewEnabled() {
        return isCheckoutEnabled()
                && properties.getAutoRenew().isEnabled()
                && properties.getProviders().getStripe().isAutoRenewEnabled();
    }

    @Override
    public String autoRenewSignMode() {
        return SIGN_MODE_CHECKOUT_SUBSCRIPTION;
    }

    @Override
    public boolean supportsCustomerPortal() {
        return true;
    }

    @Override
    public boolean supportsRemoteClose() {
        return true;
    }

    @Override
    public boolean guaranteesPreAuthRemoteClose() {
        return true;
    }

    @Override
    public GatewayCheckoutResult createCheckout(GatewayCheckoutCommand command) {
        long stripeExpiresEpochSeconds = computeStripeExpiresAtEpochSeconds(command.expiresAt(), Instant.now());

        SessionCreateParams.LineItem.PriceData.ProductData productData =
                SessionCreateParams.LineItem.PriceData.ProductData.builder()
                        .setName(command.subject())
                        .build();
        SessionCreateParams.LineItem.PriceData priceData =
                SessionCreateParams.LineItem.PriceData.builder()
                        .setCurrency(command.currency().name().toLowerCase(Locale.ROOT))
                        .setUnitAmount(command.amountMinor())
                        .setProductData(productData)
                        .build();
        SessionCreateParams.LineItem lineItem =
                SessionCreateParams.LineItem.builder()
                        .setQuantity(1L)
                        .setPriceData(priceData)
                        .build();

        SessionCreateParams params = SessionCreateParams.builder()
                .setMode(SessionCreateParams.Mode.PAYMENT)
                .setSuccessUrl(command.returnUrl())
                .setCancelUrl(command.cancelUrl())
                .setClientReferenceId(command.orderNo())
                .setExpiresAt(stripeExpiresEpochSeconds)
                .putMetadata("orderNo", command.orderNo())
                .putMetadata("tenantId", String.valueOf(command.tenantId()))
                .addLineItem(lineItem)
                .build();

        RequestOptions options = RequestOptions.builder()
                .setIdempotencyKey("checkout-" + command.orderNo())
                .build();

        try {
            Session session = client().checkout().sessions().create(params, options);
            if (session == null || !hasText(session.getId()) || !hasText(session.getUrl())) {
                throw new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
            }
            return new GatewayCheckoutResult(session.getId(), CheckoutType.REDIRECT_URL, session.getUrl());
        } catch (InvalidRequestException | AuthenticationException ex) {
            log.warn("stripe_checkout_rejected orderNo={} statusCode={} code={}",
                    command.orderNo(), ex.getStatusCode(), ex.getCode());
            throw new ClientException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        } catch (StripeException ex) {
            log.warn("stripe_checkout_exception orderNo={} statusCode={} code={}",
                    command.orderNo(), ex.getStatusCode(), ex.getCode(), ex);
            throw new ServerException("Stripe 创建收银会话失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    @Override
    public GatewaySubscriptionCheckoutResult createSubscriptionCheckout(GatewaySubscriptionCheckoutCommand command) {
        String customerId = resolveOrCreateCustomer(command);
        String couponId = null;
        if (command.firstMonthDiscounted()) {
            couponId = ensureFirstMonthDiscountCoupon();
        }

        long stripeExpiresEpochSeconds = computeStripeExpiresAtEpochSeconds(command.expiresAt(), Instant.now());
        SessionCreateParams.LineItem.PriceData.ProductData productData =
                SessionCreateParams.LineItem.PriceData.ProductData.builder()
                        .setName(command.subject())
                        .build();
        SessionCreateParams.LineItem.PriceData.Recurring recurring =
                SessionCreateParams.LineItem.PriceData.Recurring.builder()
                        .setInterval(SessionCreateParams.LineItem.PriceData.Recurring.Interval.MONTH)
                        .setIntervalCount(1L)
                        .build();
        SessionCreateParams.LineItem.PriceData priceData =
                SessionCreateParams.LineItem.PriceData.builder()
                        .setCurrency(command.currency().name().toLowerCase(Locale.ROOT))
                        .setUnitAmount(command.recurringAmountMinor())
                        .setRecurring(recurring)
                        .setProductData(productData)
                        .build();
        SessionCreateParams.LineItem lineItem =
                SessionCreateParams.LineItem.builder()
                        .setQuantity(1L)
                        .setPriceData(priceData)
                        .build();

        SessionCreateParams.SubscriptionData subscriptionData =
                SessionCreateParams.SubscriptionData.builder()
                        .putMetadata("subscriptionNo", command.subscriptionNo())
                        .putMetadata("tenantId", String.valueOf(command.tenantId()))
                        .putMetadata("initialOrderNo", command.orderNo())
                        .putMetadata("subscriberUserId", String.valueOf(command.subscriberUserId()))
                        .build();

        SessionCreateParams.Builder paramsBuilder = SessionCreateParams.builder()
                .setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                .setCustomer(customerId)
                .setSuccessUrl(command.returnUrl())
                .setCancelUrl(command.cancelUrl())
                .setClientReferenceId(command.orderNo())
                .setExpiresAt(stripeExpiresEpochSeconds)
                .putMetadata("orderNo", command.orderNo())
                .putMetadata("subscriptionNo", command.subscriptionNo())
                .putMetadata("tenantId", String.valueOf(command.tenantId()))
                .putMetadata("subscriberUserId", String.valueOf(command.subscriberUserId()))
                .setSubscriptionData(subscriptionData)
                .addLineItem(lineItem);
        if (hasText(couponId)) {
            paramsBuilder.addDiscount(SessionCreateParams.Discount.builder().setCoupon(couponId).build());
        }

        String idempotencyKey = hasText(command.idempotencyKey())
                ? command.idempotencyKey() : "sub-checkout-" + command.orderNo();
        RequestOptions options = RequestOptions.builder()
                .setIdempotencyKey(idempotencyKey)
                .build();

        try {
            Session session = client().checkout().sessions().create(paramsBuilder.build(), options);
            if (session == null || !hasText(session.getId()) || !hasText(session.getUrl())) {
                throw new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
            }
            return new GatewaySubscriptionCheckoutResult(
                    session.getId(), customerId, CheckoutType.REDIRECT_URL, session.getUrl());
        } catch (RateLimitException ex) {
            log.warn("stripe_sub_checkout_rate_limited orderNo={} subNo={}",
                    command.orderNo(), command.subscriptionNo());
            throw new ServerException("Stripe 限流，请稍后重试", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        } catch (InvalidRequestException ex) {
            // 若后台手工删除了已缓存的 88 折 Coupon，清除本地缓存并自愈重建后重试一次。
            if (hasText(couponId) && isMissingCouponError(ex)) {
                verifiedCouponId = null;
                String refreshedCoupon = ensureFirstMonthDiscountCoupon();
                RequestOptions retryOptions = RequestOptions.builder()
                        .setIdempotencyKey(idempotencyKey + "-r1")
                        .build();
                try {
                    Session retrySession = client().checkout().sessions().create(paramsBuilder.build(), retryOptions);
                    if (retrySession == null || !hasText(retrySession.getId()) || !hasText(retrySession.getUrl())) {
                        throw new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
                    }
                    log.info("stripe_sub_checkout_recovered_coupon orderNo={} couponId={}",
                            command.orderNo(), refreshedCoupon);
                    return new GatewaySubscriptionCheckoutResult(
                            retrySession.getId(), customerId, CheckoutType.REDIRECT_URL, retrySession.getUrl());
                } catch (StripeException retryEx) {
                    log.warn("stripe_sub_checkout_retry_failed orderNo={} subNo={} code={}",
                            command.orderNo(), command.subscriptionNo(), retryEx.getCode(), retryEx);
                    throw new ServerException("Stripe 重试创建订阅收银会话失败", retryEx,
                            BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
                }
            }
            log.warn("stripe_sub_checkout_rejected orderNo={} subNo={} statusCode={} code={}",
                    command.orderNo(), command.subscriptionNo(), ex.getStatusCode(), ex.getCode());
            throw new ClientException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        } catch (AuthenticationException ex) {
            log.warn("stripe_sub_checkout_auth_rejected orderNo={} subNo={} statusCode={} code={}",
                    command.orderNo(), command.subscriptionNo(), ex.getStatusCode(), ex.getCode());
            throw new ClientException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        } catch (StripeException ex) {
            log.warn("stripe_sub_checkout_exception orderNo={} subNo={} statusCode={} code={}",
                    command.orderNo(), command.subscriptionNo(), ex.getStatusCode(), ex.getCode(), ex);
            throw new ServerException("Stripe 创建订阅收银会话失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    private String resolveOrCreateCustomer(GatewaySubscriptionCheckoutCommand command) {
        if (hasText(command.existingCustomerId())) {
            return command.existingCustomerId().trim();
        }
        CustomerCreateParams params = CustomerCreateParams.builder()
                .setDescription("Verse Tenant " + command.tenantId() + " Subscriber " + command.subscriberUserId())
                .putMetadata("tenantId", String.valueOf(command.tenantId()))
                .putMetadata("subscriberUserId", String.valueOf(command.subscriberUserId()))
                .build();
        RequestOptions options = RequestOptions.builder()
                .setIdempotencyKey("cust-t" + command.tenantId() + "-u" + command.subscriberUserId()
                        + "-" + command.subscriptionNo())
                .build();
        try {
            Customer customer = client().customers().create(params, options);
            if (customer == null || !hasText(customer.getId())) {
                throw new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
            }
            return customer.getId();
        } catch (InvalidRequestException | AuthenticationException ex) {
            log.warn("stripe_customer_create_rejected tenantId={} userId={} code={}",
                    command.tenantId(), command.subscriberUserId(), ex.getCode());
            throw new ClientException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        } catch (StripeException ex) {
            log.warn("stripe_customer_create_exception tenantId={} userId={} code={}",
                    command.tenantId(), command.subscriberUserId(), ex.getCode(), ex);
            throw new ServerException("Stripe 创建客户失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    private String ensureFirstMonthDiscountCoupon() {
        String couponId = blankToNull(properties.getProviders().getStripe().getFirstMonthDiscountCouponId());
        if (couponId == null) {
            couponId = "verse_auto_renew_12off_once";
        }
        if (couponId.equals(verifiedCouponId)) {
            return couponId;
        }
        // 不持有对象锁执行远程 HTTP 调用，并发场景由 Stripe 幂等键 + resource_already_exists 回查收敛。
        try {
            Coupon existing = client().coupons().retrieve(couponId);
            validateCouponSpec(couponId, existing);
            verifiedCouponId = couponId;
            return couponId;
        } catch (InvalidRequestException ex) {
            if (ex.getStatusCode() == null || ex.getStatusCode() != 404) {
                log.error("stripe_coupon_retrieve_invalid couponId={} statusCode={} code={}",
                        couponId, ex.getStatusCode(), ex.getCode());
                throw new ServerException("校验 Stripe 首月折扣券失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
            }
        } catch (StripeException ex) {
            log.warn("stripe_coupon_retrieve_error couponId={} statusCode={} code={}",
                    couponId, ex.getStatusCode(), ex.getCode(), ex);
            throw new ServerException("查询 Stripe 首月折扣券失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }

        CouponCreateParams createParams = CouponCreateParams.builder()
                .setId(couponId)
                .setName("Verse Auto-Renew First Month 12% Off")
                .setPercentOff(FIRST_MONTH_DISCOUNT_PERCENT)
                .setDuration(CouponCreateParams.Duration.ONCE)
                .build();
        RequestOptions createOptions = RequestOptions.builder()
                .setIdempotencyKey("coupon-" + couponId)
                .build();
        try {
            Coupon created = client().coupons().create(createParams, createOptions);
            validateCouponSpec(couponId, created);
            verifiedCouponId = couponId;
            return couponId;
        } catch (InvalidRequestException ex) {
            if ("resource_already_exists".equals(ex.getCode())) {
                try {
                    Coupon existing = client().coupons().retrieve(couponId);
                    validateCouponSpec(couponId, existing);
                    verifiedCouponId = couponId;
                    return couponId;
                } catch (StripeException nested) {
                    throw new ServerException("复核 Stripe 首月折扣券失败", nested,
                            BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
                }
            }
            log.error("stripe_coupon_create_invalid couponId={} code={}", couponId, ex.getCode());
            throw new ServerException("创建 Stripe 首月折扣券失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        } catch (StripeException ex) {
            log.warn("stripe_coupon_create_error couponId={} statusCode={} code={}",
                    couponId, ex.getStatusCode(), ex.getCode(), ex);
            throw new ServerException("创建 Stripe 首月折扣券失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    private static boolean isMissingCouponError(InvalidRequestException ex) {
        if (ex == null) {
            return false;
        }
        String code = Objects.toString(ex.getCode(), "").toLowerCase(Locale.ROOT);
        String msg = Objects.toString(ex.getMessage(), "").toLowerCase(Locale.ROOT);
        return ("resource_missing".equals(code) || msg.contains("no such coupon"))
                && msg.contains("coupon");
    }

    private static void validateCouponSpec(String couponId, Coupon coupon) {
        boolean valid = coupon != null
                && Boolean.TRUE.equals(coupon.getValid())
                && coupon.getPercentOff() != null
                && coupon.getPercentOff().compareTo(FIRST_MONTH_DISCOUNT_PERCENT) == 0
                && "once".equalsIgnoreCase(coupon.getDuration());
        if (!valid) {
            log.error("stripe_coupon_spec_mismatch couponId={} valid={} percentOff={} duration={}",
                    couponId,
                    coupon == null ? null : coupon.getValid(),
                    coupon == null ? null : coupon.getPercentOff(),
                    coupon == null ? null : coupon.getDuration());
            throw new ServerException("Stripe 首月 88 折 Coupon 配置不合规，请联系运维核查",
                    BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    @Override
    public GatewayWebhookEvent parseAndVerifyWebhook(GatewayWebhookRequest request) {
        if (!isSettlementConfigured()) {
            throw new WebhookVerificationException(400, "PROVIDER_NOT_CONFIGURED", "Stripe 未配置结算凭据");
        }
        String sigHeader = request.headers() == null ? null : request.headers().get(HEADER_SIGNATURE);
        if (!hasText(sigHeader)) {
            throw new WebhookVerificationException(400, "MISSING_SIGNATURE", "Stripe 回调缺少签名头");
        }
        String rawPayload = new String(request.rawBody(), StandardCharsets.UTF_8);
        Event event;
        try {
            event = Webhook.constructEvent(
                    rawPayload, sigHeader, properties.getProviders().getStripe().getWebhookSecret().trim());
        } catch (SignatureVerificationException ex) {
            throw new WebhookVerificationException(400, "INVALID_SIGNATURE", "Stripe Webhook 签名校验失败");
        } catch (RuntimeException ex) {
            throw new WebhookVerificationException(400, "MALFORMED_PAYLOAD", "Stripe Webhook 报文格式非法");
        }
        return normalizeStripeEvent(event, this::lookupInvoiceForEnrichment, this::lookupSubscriptionForEnrichment);
    }

    private Invoice lookupInvoiceForEnrichment(String invoiceId) {
        if (!hasText(invoiceId)) {
            return null;
        }
        try {
            com.stripe.param.InvoiceRetrieveParams params = com.stripe.param.InvoiceRetrieveParams.builder()
                    .addExpand("subscription")
                    .build();
            return client().invoices().retrieve(invoiceId.trim(), params);
        } catch (StripeException ex) {
            log.warn("stripe_webhook_enrich_invoice_failed invoiceId={} statusCode={} code={}",
                    invoiceId, ex.getStatusCode(), ex.getCode(), ex);
            throw new ServerException("补查 Stripe 订阅发票失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    private Subscription lookupSubscriptionForEnrichment(String subscriptionId) {
        if (!hasText(subscriptionId)) {
            return null;
        }
        try {
            return client().subscriptions().retrieve(subscriptionId.trim());
        } catch (StripeException ex) {
            log.warn("stripe_webhook_enrich_subscription_failed subscriptionId={} statusCode={} code={}",
                    subscriptionId, ex.getStatusCode(), ex.getCode(), ex);
            throw new ServerException("补查 Stripe 订阅详情失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    @Override
    public GatewayOrderQueryResult queryOrder(String orderNo, String providerSessionId, String providerTradeNo) {
        if (!hasText(providerSessionId)) {
            return new GatewayOrderQueryResult(GatewayPaymentState.NOT_FOUND, null, null, null, null, "NO_SESSION_ID");
        }
        try {
            SessionRetrieveParams retrieveParams = SessionRetrieveParams.builder()
                    .addExpand("invoice")
                    .addExpand("subscription")
                    .build();
            Session session = client().checkout().sessions().retrieve(providerSessionId.trim(), retrieveParams);
            if (session == null) {
                return new GatewayOrderQueryResult(GatewayPaymentState.NOT_FOUND, null, null, null, null, "NULL");
            }
            return toQueryResult(session);
        } catch (InvalidRequestException ex) {
            if (ex.getStatusCode() != null && ex.getStatusCode() == 404) {
                return new GatewayOrderQueryResult(
                        GatewayPaymentState.NOT_FOUND, null, null, null, null, "RESOURCE_MISSING");
            }
            log.warn("stripe_query_invalid orderNo={} code={}", orderNo, ex.getCode(), ex);
            throw new ServerException("查询 Stripe 会话失败", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        } catch (StripeException ex) {
            log.warn("stripe_query_exception orderNo={} statusCode={} code={}",
                    orderNo, ex.getStatusCode(), ex.getCode(), ex);
            throw new ServerException("查询 Stripe 会话失败", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
    }

    @Override
    public GatewayAgreementQueryResult queryAgreement(String subscriptionNo, String providerSubscriptionId) {
        if (!hasText(providerSubscriptionId)) {
            return new GatewayAgreementQueryResult(
                    GatewayAgreementQueryResult.AgreementState.NOT_FOUND, null, null, null, null, null, "NO_SUB_ID");
        }
        try {
            Subscription sub = client().subscriptions().retrieve(providerSubscriptionId.trim());
            if (sub == null) {
                return new GatewayAgreementQueryResult(
                        GatewayAgreementQueryResult.AgreementState.NOT_FOUND, null, null, null, null, null, "NULL");
            }
            return mapSubscriptionAgreement(sub);
        } catch (InvalidRequestException ex) {
            if (ex.getStatusCode() != null && ex.getStatusCode() == 404) {
                return new GatewayAgreementQueryResult(
                        GatewayAgreementQueryResult.AgreementState.NOT_FOUND,
                        providerSubscriptionId, null, null, null, null, "RESOURCE_MISSING");
            }
            throw new ServerException("查询 Stripe 订阅失败", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        } catch (StripeException ex) {
            throw new ServerException("查询 Stripe 订阅失败", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
    }

    @Override
    public GatewayRecurringChargeResult chargeRecurring(GatewayRecurringChargeCommand command) {
        if (!hasText(command.providerInvoiceId())) {
            return GatewayRecurringChargeResult.failedPayment("MISSING_INVOICE_ID", "Stripe 重试扣款缺少发票号");
        }
        InvoicePayParams params = InvoicePayParams.builder()
                .setOffSession(true)
                .build();
        RequestOptions options = RequestOptions.builder()
                .setIdempotencyKey(command.idempotencyKey())
                .build();
        try {
            Invoice invoice = client().invoices().pay(command.providerInvoiceId().trim(), params, options);
            if (invoice != null && (Boolean.TRUE.equals(invoice.getPaid())
                    || "paid".equalsIgnoreCase(invoice.getStatus()))) {
                PeriodWindow window = resolveInvoicePeriod(invoice, null);
                LocalDateTime paidAt = resolveInvoicePaidAt(invoice);
                return GatewayRecurringChargeResult.paid(
                        resolveCanonicalInvoiceTradeNo(invoice),
                        blankToNull(invoice.getId()),
                        invoice.getAmountPaid(),
                        upperOrNull(invoice.getCurrency()),
                        paidAt,
                        window.start(),
                        window.end());
            }
            return GatewayRecurringChargeResult.failedPayment(
                    "STRIPE_INVOICE_NOT_PAID",
                    invoice == null ? "Stripe 发票扣款返回空" : "Stripe 发票未支付: " + invoice.getStatus());
        } catch (RateLimitException ex) {
            log.warn("stripe_invoice_pay_rate_limited subNo={} invoiceId={}",
                    command.subscriptionNo(), command.providerInvoiceId());
            return GatewayRecurringChargeResult.unknownPendingQuery("RATE_LIMITED", truncate(ex.getMessage(), 200));
        } catch (CardException ex) {
            String code = hasText(ex.getDeclineCode()) ? ex.getDeclineCode()
                    : (hasText(ex.getCode()) ? ex.getCode() : "CARD_DECLINED");
            log.info("stripe_invoice_pay_card_declined subNo={} invoiceId={} code={}",
                    command.subscriptionNo(), command.providerInvoiceId(), code);
            return GatewayRecurringChargeResult.failedPayment(code, truncate(ex.getMessage(), 200));
        } catch (InvalidRequestException ex) {
            String msg = Objects.toString(ex.getMessage(), "");
            String lowerMsg = msg.toLowerCase(Locale.ROOT);
            if ("invoice_already_paid".equals(ex.getCode()) || lowerMsg.contains("already paid")) {
                try {
                    GatewayInvoiceQueryResult queried = queryInvoice(command.providerInvoiceId());
                    if (queried.state() == GatewayInvoiceQueryResult.InvoiceState.PAID) {
                        return GatewayRecurringChargeResult.paid(
                                queried.providerTradeNo(), queried.providerInvoiceId(),
                                queried.paidAmountMinor(), queried.currency(),
                                queried.paidAt(), queried.periodStart(), queried.periodEnd());
                    }
                } catch (RuntimeException queryEx) {
                    log.warn("stripe_invoice_already_paid_query_failed subNo={} invoiceId={}",
                            command.subscriptionNo(), command.providerInvoiceId(), queryEx);
                    return GatewayRecurringChargeResult.unknownPendingQuery(
                            "INVOICE_QUERY_FAILED", truncate(queryEx.getMessage(), 200));
                }
            }
            if ((ex.getStatusCode() != null && ex.getStatusCode() == 404)
                    || lowerMsg.contains("invoice is void")
                    || lowerMsg.contains("marked uncollectible")
                    || lowerMsg.contains("already void")
                    || lowerMsg.contains("uncollectible")) {
                // 单张发票作废不必然等价于父订阅已解约：必须核验父订阅状态后再决定是否按渠道侧已解绑处理。
                if (hasText(command.providerSubscriptionId())) {
                    try {
                        GatewayAgreementQueryResult agreement = queryAgreement(
                                command.subscriptionNo(), command.providerSubscriptionId());
                        if (agreement.state() == GatewayAgreementQueryResult.AgreementState.CANCELED
                                || agreement.state() == GatewayAgreementQueryResult.AgreementState.NOT_FOUND) {
                            return GatewayRecurringChargeResult.unboundOnProvider(
                                    hasText(ex.getCode()) ? ex.getCode() : "INVOICE_AND_SUB_CLOSED",
                                    truncate(msg, 200));
                        }
                    } catch (RuntimeException verifyEx) {
                        log.warn("stripe_invoice_closed_sub_verify_failed subNo={} invoiceId={}",
                                command.subscriptionNo(), command.providerInvoiceId(), verifyEx);
                        return GatewayRecurringChargeResult.unknownPendingQuery(
                                "SUB_VERIFY_FAILED", truncate(verifyEx.getMessage(), 200));
                    }
                }
                return GatewayRecurringChargeResult.failedPayment(
                        hasText(ex.getCode()) ? ex.getCode() : "INVOICE_CLOSED", truncate(msg, 200));
            }
            return GatewayRecurringChargeResult.failedPayment(
                    hasText(ex.getCode()) ? ex.getCode() : "STRIPE_INVALID_REQUEST", truncate(msg, 200));
        } catch (StripeException ex) {
            log.warn("stripe_invoice_pay_unknown subNo={} invoiceId={} statusCode={} code={}",
                    command.subscriptionNo(), command.providerInvoiceId(), ex.getStatusCode(), ex.getCode(), ex);
            return GatewayRecurringChargeResult.unknownPendingQuery(
                    hasText(ex.getCode()) ? ex.getCode() : "STRIPE_GATEWAY_ERROR", truncate(ex.getMessage(), 200));
        }
    }

    @Override
    public GatewayInvoiceQueryResult queryInvoice(String providerInvoiceId) {
        if (!hasText(providerInvoiceId)) {
            return new GatewayInvoiceQueryResult(
                    GatewayInvoiceQueryResult.InvoiceState.NOT_FOUND, null, null, null, null, null, null, null, "EMPTY");
        }
        try {
            Invoice invoice = client().invoices().retrieve(providerInvoiceId.trim());
            if (invoice == null) {
                return new GatewayInvoiceQueryResult(
                        GatewayInvoiceQueryResult.InvoiceState.NOT_FOUND, providerInvoiceId, null,
                        null, null, null, null, null, "NULL");
            }
            String status = blankToNull(invoice.getStatus());
            if (Boolean.TRUE.equals(invoice.getPaid()) || "paid".equalsIgnoreCase(status)) {
                PeriodWindow window = resolveInvoicePeriod(invoice, null);
                return new GatewayInvoiceQueryResult(
                        GatewayInvoiceQueryResult.InvoiceState.PAID,
                        blankToNull(invoice.getId()),
                        resolveCanonicalInvoiceTradeNo(invoice),
                        invoice.getAmountPaid(),
                        upperOrNull(invoice.getCurrency()),
                        resolveInvoicePaidAt(invoice),
                        window.start(),
                        window.end(),
                        status);
            }
            if ("open".equalsIgnoreCase(status) || "draft".equalsIgnoreCase(status)) {
                return new GatewayInvoiceQueryResult(
                        GatewayInvoiceQueryResult.InvoiceState.OPEN,
                        blankToNull(invoice.getId()),
                        null, null, upperOrNull(invoice.getCurrency()), null, null, null, status);
            }
            return new GatewayInvoiceQueryResult(
                    GatewayInvoiceQueryResult.InvoiceState.CLOSED,
                    blankToNull(invoice.getId()),
                    null, null, upperOrNull(invoice.getCurrency()), null, null, null, status);
        } catch (InvalidRequestException ex) {
            if (ex.getStatusCode() != null && ex.getStatusCode() == 404) {
                return new GatewayInvoiceQueryResult(
                        GatewayInvoiceQueryResult.InvoiceState.NOT_FOUND, providerInvoiceId, null,
                        null, null, null, null, null, "RESOURCE_MISSING");
            }
            throw new ServerException("查询 Stripe 发票失败", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        } catch (StripeException ex) {
            throw new ServerException("查询 Stripe 发票失败", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
    }

    @Override
    public GatewayUnbindResult unbindSubscription(GatewayUnbindCommand command) {
        String subId = blankToNull(command.providerSubscriptionId());
        if (subId == null) {
            return GatewayUnbindResult.alreadyUnbound();
        }
        BillingRemoteUnbindMode mode = command.mode() == null
                ? BillingRemoteUnbindMode.IMMEDIATE : command.mode();
        RequestOptions options = RequestOptions.builder()
                .setIdempotencyKey(hasText(command.idempotencyKey())
                        ? command.idempotencyKey() : "unbind-" + command.subscriptionNo() + "-" + mode.name())
                .build();
        try {
            if (mode == BillingRemoteUnbindMode.AT_PERIOD_END) {
                SubscriptionUpdateParams params = SubscriptionUpdateParams.builder()
                        .setCancelAtPeriodEnd(true)
                        .build();
                client().subscriptions().update(subId, params, options);
                return GatewayUnbindResult.confirmed();
            }
            boolean alreadyUnbound = false;
            try {
                client().subscriptions().cancel(subId, SubscriptionCancelParams.builder().build(), options);
            } catch (RateLimitException ex) {
                return GatewayUnbindResult.retryableError("RATE_LIMITED", truncate(ex.getMessage(), 200));
            } catch (InvalidRequestException ex) {
                if (isAlreadyCanceledError(ex)) {
                    alreadyUnbound = true;
                } else {
                    return GatewayUnbindResult.retryableError(
                            hasText(ex.getCode()) ? ex.getCode() : "STRIPE_CANCEL_INVALID",
                            truncate(ex.getMessage(), 200));
                }
            }

            if (hasText(command.providerInvoiceId())) {
                voidOpenInvoiceBestEffort(command.providerInvoiceId().trim(), command.idempotencyKey());
            }
            return alreadyUnbound ? GatewayUnbindResult.alreadyUnbound() : GatewayUnbindResult.confirmed();
        } catch (RateLimitException ex) {
            log.warn("stripe_unbind_rate_limited subNo={} subId={}", command.subscriptionNo(), subId);
            return GatewayUnbindResult.retryableError("RATE_LIMITED", truncate(ex.getMessage(), 200));
        } catch (InvalidRequestException ex) {
            if (isAlreadyCanceledError(ex)) {
                return GatewayUnbindResult.alreadyUnbound();
            }
            log.warn("stripe_unbind_invalid subNo={} subId={} code={}", command.subscriptionNo(), subId, ex.getCode());
            return GatewayUnbindResult.retryableError(
                    hasText(ex.getCode()) ? ex.getCode() : "STRIPE_UNBIND_INVALID",
                    truncate(ex.getMessage(), 200));
        } catch (StripeException ex) {
            log.warn("stripe_unbind_exception subNo={} subId={} statusCode={} code={}",
                    command.subscriptionNo(), subId, ex.getStatusCode(), ex.getCode(), ex);
            return GatewayUnbindResult.retryableError(
                    hasText(ex.getCode()) ? ex.getCode() : "STRIPE_GATEWAY_ERROR",
                    truncate(ex.getMessage(), 200));
        }
    }

    private void voidOpenInvoiceBestEffort(String invoiceId, String baseIdempotencyKey) throws StripeException {
        RequestOptions voidOptions = RequestOptions.builder()
                .setIdempotencyKey((hasText(baseIdempotencyKey) ? baseIdempotencyKey : invoiceId) + "-void")
                .build();
        try {
            client().invoices().voidInvoice(invoiceId, voidOptions);
        } catch (RateLimitException ex) {
            throw ex;
        } catch (InvalidRequestException ex) {
            // 发票已支付/已作废/非 open 状态时幂等忽略，不阻塞解约确认。
            log.info("stripe_invoice_void_skipped invoiceId={} code={}", invoiceId, ex.getCode());
        }
    }

    @Override
    public String createCustomerPortalUrl(String providerCustomerId, String returnUrl) {
        if (!hasText(providerCustomerId) || !hasText(returnUrl)) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED);
        }
        com.stripe.param.billingportal.SessionCreateParams params =
                com.stripe.param.billingportal.SessionCreateParams.builder()
                        .setCustomer(providerCustomerId.trim())
                        .setReturnUrl(returnUrl.trim())
                        .build();
        try {
            com.stripe.model.billingportal.Session portalSession = client().billingPortal().sessions().create(params);
            if (portalSession == null || !hasText(portalSession.getUrl())) {
                throw new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
            }
            return portalSession.getUrl();
        } catch (RateLimitException ex) {
            log.warn("stripe_portal_rate_limited customerId={}", providerCustomerId);
            throw new ServerException("Stripe 门户限流，请稍后重试", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        } catch (InvalidRequestException | AuthenticationException ex) {
            log.warn("stripe_portal_rejected customerId={} code={}", providerCustomerId, ex.getCode());
            throw new ClientException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        } catch (StripeException ex) {
            log.warn("stripe_portal_exception customerId={} statusCode={} code={}",
                    providerCustomerId, ex.getStatusCode(), ex.getCode(), ex);
            throw new ServerException("创建 Stripe 客户门户链接失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    @Override
    public GatewayCloseOutcome closeOrder(String orderNo, String providerSessionId) {
        if (!hasText(providerSessionId)) {
            return GatewayCloseOutcome.CLOSED_CONFIRMED;
        }
        try {
            Session expired = client().checkout().sessions().expire(providerSessionId.trim());
            if (expired != null && "expired".equalsIgnoreCase(expired.getStatus())) {
                return GatewayCloseOutcome.CLOSED_CONFIRMED;
            }
            return GatewayCloseOutcome.FAILED;
        } catch (StripeException ex) {
            // Stripe 对已过期和已支付 Session 调用 expire 均抛 InvalidRequestException，统一返 FAILED 交二次查单区分。
            log.warn("stripe_expire_exception orderNo={} statusCode={} code={}",
                    orderNo, ex.getStatusCode(), ex.getCode());
            return GatewayCloseOutcome.FAILED;
        }
    }

    @Override
    public GatewayRefundResult refundOrder(GatewayRefundCommand command) {
        StripeRefundTarget target = resolveRefundTarget(command.targetProviderTradeNo(), command.providerSessionId());
        if (target == null) {
            return GatewayRefundResult.failedTerminal("STRIPE_NO_PAYMENT_INTENT",
                    "无法定位 Stripe PaymentIntent 或 Charge，转人工审核");
        }
        RefundCreateParams.Builder paramsBuilder = RefundCreateParams.builder()
                .setAmount(command.refundAmountMinor())
                .setReason(RefundCreateParams.Reason.REQUESTED_BY_CUSTOMER)
                .putMetadata("orderNo", command.orderNo())
                .putMetadata("refundNo", command.refundNo())
                .putMetadata("reasonCode", command.reasonCode());
        if (target.isCharge()) {
            paramsBuilder.setCharge(target.id());
        } else {
            paramsBuilder.setPaymentIntent(target.id());
        }
        RequestOptions requestOptions = RequestOptions.builder()
                .setIdempotencyKey(command.refundNo())
                .build();

        try {
            Refund refund = client().refunds().create(paramsBuilder.build(), requestOptions);
            return mapStripeRefund(refund, command.refundAmountMinor());
        } catch (RateLimitException ex) {
            // RateLimitException 继承 InvalidRequestException，必须置于其前按可重试处理。
            log.warn("stripe_refund_rate_limited orderNo={} refundNo={}", command.orderNo(), command.refundNo());
            throw new ServerException("Stripe 退款接口触发限流", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        } catch (InvalidRequestException ex) {
            if ("charge_already_refunded".equals(ex.getCode())) {
                GatewayRefundResult queried = queryRefund(new GatewayRefundQueryCommand(
                        command.orderNo(), target.id(), command.refundNo(), null, command.refundAmountMinor()));
                if (queried.state() == GatewayRefundState.SUCCEEDED) {
                    return queried;
                }
            }
            log.warn("stripe_refund_invalid orderNo={} refundNo={} code={}",
                    command.orderNo(), command.refundNo(), ex.getCode());
            return GatewayRefundResult.failedTerminal(
                    hasText(ex.getCode()) ? ex.getCode() : "STRIPE_INVALID_REQUEST",
                    truncate(ex.getMessage(), 255));
        } catch (IdempotencyException | CardException | AuthenticationException ex) {
            log.warn("stripe_refund_terminal_error orderNo={} refundNo={} type={} code={}",
                    command.orderNo(), command.refundNo(), ex.getClass().getSimpleName(), ex.getCode());
            return GatewayRefundResult.failedTerminal(
                    hasText(ex.getCode()) ? ex.getCode() : ex.getClass().getSimpleName(),
                    truncate(ex.getMessage(), 255));
        } catch (StripeException ex) {
            log.warn("stripe_refund_retryable orderNo={} refundNo={} statusCode={} code={}",
                    command.orderNo(), command.refundNo(), ex.getStatusCode(), ex.getCode(), ex);
            throw new ServerException("调用 Stripe 退款接口异常", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    @Override
    public GatewayRefundResult queryRefund(GatewayRefundQueryCommand command) {
        try {
            if (hasText(command.providerRefundNo())) {
                Refund refund = client().refunds().retrieve(command.providerRefundNo().trim());
                return mapStripeRefund(refund, command.expectedAmountMinor());
            }
            StripeRefundTarget target = resolveRefundTarget(command.targetProviderTradeNo(), null);
            if (target == null) {
                return GatewayRefundResult.failedTerminal("STRIPE_NO_PAYMENT_INTENT",
                        "无法解析 Stripe PaymentIntent 或 Charge");
            }
            RefundListParams.Builder listBuilder = RefundListParams.builder().setLimit(10L);
            if (target.isCharge()) {
                listBuilder.setCharge(target.id());
            } else {
                listBuilder.setPaymentIntent(target.id());
            }
            StripeCollection<Refund> collection = client().refunds().list(listBuilder.build());
            if (collection == null || collection.getData() == null) {
                return GatewayRefundResult.notFound();
            }
            for (Refund item : collection.getData()) {
                if (item != null && item.getMetadata() != null
                        && Objects.equals(command.refundNo(), item.getMetadata().get("refundNo"))) {
                    return mapStripeRefund(item, command.expectedAmountMinor());
                }
            }
            return GatewayRefundResult.notFound();
        } catch (RateLimitException ex) {
            throw new ServerException("Stripe 退款查单限流", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        } catch (InvalidRequestException ex) {
            if (ex.getStatusCode() != null && ex.getStatusCode() == 404) {
                return GatewayRefundResult.notFound();
            }
            return GatewayRefundResult.failedTerminal(
                    hasText(ex.getCode()) ? ex.getCode() : "STRIPE_REFUND_QUERY_INVALID",
                    truncate(ex.getMessage(), 255));
        } catch (StripeException ex) {
            throw new ServerException("查询 Stripe 退款状态异常", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
    }

    static GatewayRefundResult mapStripeRefund(Refund refund, long expectedAmountMinor) {
        if (refund == null) {
            return GatewayRefundResult.notFound();
        }
        String status = refund.getStatus() == null ? "" : refund.getStatus().trim().toLowerCase(Locale.ROOT);
        if ("succeeded".equals(status)) {
            if (refund.getAmount() == null || refund.getAmount().longValue() != expectedAmountMinor) {
                return GatewayRefundResult.failedTerminal("REFUND_AMOUNT_MISMATCH",
                        "Stripe 返回退款金额与预期实付不一致");
            }
            LocalDateTime refundedAt = refund.getCreated() == null ? null
                    : LocalDateTime.ofInstant(Instant.ofEpochSecond(refund.getCreated()), SHANGHAI);
            return GatewayRefundResult.succeeded(blankToNull(refund.getId()), refundedAt);
        }
        if ("pending".equals(status) || "requires_action".equals(status)) {
            return GatewayRefundResult.processing(blankToNull(refund.getId()), status);
        }
        return GatewayRefundResult.failedTerminal(
                hasText(refund.getFailureReason()) ? refund.getFailureReason() : "STRIPE_REFUND_" + status,
                "Stripe 退款终态异常: " + status);
    }

    static GatewayRefundResult classifyStripeRefundException(StripeException ex) {
        if (ex instanceof RateLimitException) {
            throw new ServerException("Stripe 退款接口限流", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
        if (ex instanceof InvalidRequestException
                || ex instanceof IdempotencyException
                || ex instanceof CardException
                || ex instanceof AuthenticationException) {
            return GatewayRefundResult.failedTerminal(
                    hasText(ex.getCode()) ? ex.getCode() : ex.getClass().getSimpleName(),
                    truncate(ex.getMessage(), 255));
        }
        throw new ServerException("调用 Stripe 退款接口异常", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
    }

    private StripeRefundTarget resolveRefundTarget(String tradeNo, String sessionId) {
        String candidate = blankToNull(tradeNo);
        if (candidate != null) {
            if (candidate.startsWith("pi_")) {
                return new StripeRefundTarget(candidate, false);
            }
            if (candidate.startsWith("ch_")) {
                return new StripeRefundTarget(candidate, true);
            }
            if (candidate.startsWith("in_")) {
                return resolveRefundTargetFromInvoiceId(candidate);
            }
        }
        String lookupSessionId = (candidate != null && candidate.startsWith("cs_"))
                ? candidate : blankToNull(sessionId);
        if (lookupSessionId == null || !lookupSessionId.startsWith("cs_")) {
            return null;
        }
        try {
            SessionRetrieveParams retrieveParams = SessionRetrieveParams.builder()
                    .addExpand("invoice")
                    .build();
            Session session = client().checkout().sessions().retrieve(lookupSessionId, retrieveParams);
            if (session == null) {
                return null;
            }
            String paymentIntent = blankToNull(session.getPaymentIntent());
            if (paymentIntent != null && paymentIntent.startsWith("pi_")) {
                return new StripeRefundTarget(paymentIntent, false);
            }
            Invoice invoice = session.getInvoiceObject();
            if (invoice != null) {
                return extractRefundTargetFromInvoice(invoice);
            }
            String invoiceId = blankToNull(session.getInvoice());
            if (invoiceId != null && invoiceId.startsWith("in_")) {
                return resolveRefundTargetFromInvoiceId(invoiceId);
            }
            return null;
        } catch (StripeException ex) {
            throw new ServerException("解析 Stripe 支付流水失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    private StripeRefundTarget resolveRefundTargetFromInvoiceId(String invoiceId) {
        try {
            Invoice invoice = client().invoices().retrieve(invoiceId);
            return invoice == null ? null : extractRefundTargetFromInvoice(invoice);
        } catch (StripeException ex) {
            throw new ServerException("解析 Stripe 发票支付流水失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    private static StripeRefundTarget extractRefundTargetFromInvoice(Invoice invoice) {
        String paymentIntent = blankToNull(invoice.getPaymentIntent());
        if (paymentIntent != null && paymentIntent.startsWith("pi_")) {
            return new StripeRefundTarget(paymentIntent, false);
        }
        String charge = blankToNull(invoice.getCharge());
        if (charge != null && charge.startsWith("ch_")) {
            return new StripeRefundTarget(charge, true);
        }
        return null;
    }

    private static boolean isAlreadyCanceledError(InvalidRequestException ex) {
        if (ex.getStatusCode() != null && ex.getStatusCode() == 404) {
            return true;
        }
        if ("resource_missing".equals(ex.getCode())) {
            return true;
        }
        String msg = Objects.toString(ex.getMessage(), "").toLowerCase(Locale.ROOT);
        return msg.contains("canceled") || msg.contains("no such subscription");
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private record StripeRefundTarget(String id, boolean isCharge) {
    }

    private record PeriodWindow(LocalDateTime start, LocalDateTime end) {
    }

    @Override
    public GatewayWebhookAck ackSuccess() {
        return new GatewayWebhookAck(200, CONTENT_TYPE_JSON, "{\"received\":true}");
    }

    @Override
    public GatewayWebhookAck ackFailure(int httpStatus, String reason) {
        String safeReason = hasText(reason) ? reason : "WEBHOOK_FAILED";
        return new GatewayWebhookAck(httpStatus, CONTENT_TYPE_JSON,
                JSON.toJSONString(Map.of("received", false, "reason", safeReason)));
    }

    /** 计算 Stripe Checkout 过期时间戳：严格钳制在 Stripe [33 分钟, 23h59m] 合法区间内。 */
    static long computeStripeExpiresAtEpochSeconds(LocalDateTime localExpiresAt, Instant now) {
        long minEpoch = now.plusSeconds(MIN_STRIPE_EXPIRY_MINUTES * 60L).getEpochSecond();
        long maxEpoch = now.plusSeconds(24L * 3600L - 60L).getEpochSecond();
        if (localExpiresAt == null) {
            return minEpoch;
        }
        long desiredEpoch = localExpiresAt.atZone(SHANGHAI).toEpochSecond();
        return Math.min(Math.max(desiredEpoch, minEpoch), maxEpoch);
    }

    /** 将已验签的 Stripe Event 归一化为领域事件（独立包可见以便单测直接覆盖）。 */
    static GatewayWebhookEvent normalizeStripeEvent(Event event) {
        return normalizeStripeEvent(event, id -> null, id -> null);
    }

    static GatewayWebhookEvent normalizeStripeEvent(Event event,
                                                    Function<String, Invoice> invoiceLookup,
                                                    Function<String, Subscription> subscriptionLookup) {
        String eventId = event.getId();
        String eventType = event.getType();
        if (!hasText(eventId) || !hasText(eventType)) {
            throw new WebhookVerificationException(400, "MISSING_EVENT_FIELDS", "Stripe 事件缺少 id 或 type");
        }
        EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        StripeObject obj = deserializer == null ? null : deserializer.getObject().orElse(null);
        if (obj == null) {
            if (KNOWN_STRIPE_EVENTS.contains(eventType)) {
                log.error("stripe_webhook_deserialization_empty eventId={} eventType={} eventApiVersion={} sdkApiVersion={}",
                        eventId, eventType, event.getApiVersion(), Stripe.API_VERSION);
                throw new ServerException(
                        "Stripe 事件反序列化为空，请检查 Webhook API Version 是否锁定为 " + Stripe.API_VERSION,
                        BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
            }
            return new GatewayWebhookEvent(
                    eventId, eventType, GatewayWebhookAction.IGNORED,
                    null, null, null, null, null, null,
                    JSON.toJSONString(Map.of("eventType", eventType)));
        }

        if (obj instanceof Session session) {
            return normalizeSessionEvent(event, session, invoiceLookup, subscriptionLookup);
        }
        if (obj instanceof Invoice invoice) {
            return normalizeInvoiceEvent(event, invoice, subscriptionLookup);
        }
        if (obj instanceof Subscription subscription) {
            return normalizeSubscriptionEvent(event, subscription);
        }
        return new GatewayWebhookEvent(
                eventId, eventType, GatewayWebhookAction.IGNORED,
                null, null, null, null, null, null,
                JSON.toJSONString(Map.of("eventType", eventType)));
    }

    private static GatewayWebhookEvent normalizeSessionEvent(Event event,
                                                             Session session,
                                                             Function<String, Invoice> invoiceLookup,
                                                             Function<String, Subscription> subscriptionLookup) {
        String eventType = event.getType();
        String orderNo = resolveOrderNo(session);
        String paymentStatus = session.getPaymentStatus();
        GatewayWebhookAction action = mapStripeEventToAction(eventType, paymentStatus);

        String subNo = session.getMetadata() == null ? null : blankToNull(session.getMetadata().get("subscriptionNo"));
        String subId = blankToNull(session.getSubscription());
        String customerId = blankToNull(session.getCustomer());
        String invoiceId = blankToNull(session.getInvoice());
        boolean isSubscriptionSession = "subscription".equalsIgnoreCase(session.getMode())
                || subId != null || subNo != null;

        String tradeNo = blankToNull(session.getPaymentIntent());
        Invoice resolvedInvoice = session.getInvoiceObject();
        if (action == GatewayWebhookAction.PAID && tradeNo == null && isSubscriptionSession) {
            if (resolvedInvoice == null && invoiceId != null) {
                resolvedInvoice = invoiceLookup.apply(invoiceId);
            }
            if (resolvedInvoice != null) {
                tradeNo = resolveCanonicalInvoiceTradeNo(resolvedInvoice);
            } else if (invoiceId != null) {
                tradeNo = invoiceId;
            }
        }
        if (tradeNo == null) {
            tradeNo = blankToNull(session.getId());
        }

        GatewaySubscriptionWebhookData subData = null;
        if (isSubscriptionSession) {
            Subscription resolvedSub = session.getSubscriptionObject();
            if (resolvedSub == null && resolvedInvoice != null) {
                resolvedSub = resolvedInvoice.getSubscriptionObject();
            }
            if (action == GatewayWebhookAction.PAID && resolvedSub == null && subId != null) {
                PeriodWindow invWindow = extractImmutableInvoiceLinePeriod(resolvedInvoice);
                if (invWindow.end() == null) {
                    resolvedSub = subscriptionLookup.apply(subId);
                }
            }
            PeriodWindow window = resolvePeriodFromSubOrInvoice(resolvedSub, resolvedInvoice);
            subData = new GatewaySubscriptionWebhookData(
                    subNo,
                    subId,
                    customerId,
                    invoiceId,
                    "subscription_create",
                    window.start(),
                    window.end(),
                    resolvedSub == null ? null : resolvedSub.getCancelAtPeriodEnd(),
                    resolvedSub == null ? null : blankToNull(resolvedSub.getStatus()),
                    null,
                    null);
        }

        Long paidAmountMinor = action == GatewayWebhookAction.PAID ? session.getAmountTotal() : null;
        String currency = action == GatewayWebhookAction.PAID ? upperOrNull(session.getCurrency()) : null;
        LocalDateTime paidAt = epochToShanghai(event.getCreated());

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("eventType", eventType);
        summary.put("sessionId", session.getId());
        summary.put("orderNo", orderNo);
        summary.put("subscriptionNo", subNo);
        summary.put("subscriptionId", subId);
        summary.put("paymentStatus", paymentStatus);
        summary.put("amountTotal", session.getAmountTotal());
        summary.put("currency", session.getCurrency());

        return new GatewayWebhookEvent(
                event.getId(),
                eventType,
                action,
                orderNo,
                blankToNull(session.getId()),
                tradeNo,
                paidAmountMinor,
                currency,
                paidAt,
                JSON.toJSONString(summary),
                subData);
    }

    private static GatewayWebhookEvent normalizeInvoiceEvent(Event event,
                                                             Invoice invoice,
                                                             Function<String, Subscription> subscriptionLookup) {
        String eventType = event.getType();
        String billingReason = blankToNull(invoice.getBillingReason());
        String invoiceId = blankToNull(invoice.getId());
        String subId = blankToNull(invoice.getSubscription());
        String customerId = blankToNull(invoice.getCustomer());

        Map<String, String> invoiceMeta = invoice.getSubscriptionDetails() == null
                ? null : invoice.getSubscriptionDetails().getMetadata();
        String subNo = invoiceMeta == null ? null : blankToNull(invoiceMeta.get("subscriptionNo"));
        String initialOrderNo = invoiceMeta == null ? null : blankToNull(invoiceMeta.get("initialOrderNo"));

        boolean isRelevantInvoice = ("invoice.paid".equals(eventType)
                && ("subscription_create".equalsIgnoreCase(billingReason)
                || "subscription_cycle".equalsIgnoreCase(billingReason)))
                || ("invoice.payment_failed".equals(eventType)
                && "subscription_cycle".equalsIgnoreCase(billingReason));

        Subscription resolvedSub = invoice.getSubscriptionObject();
        boolean needsSubMetadata = subNo == null
                || ("subscription_create".equalsIgnoreCase(billingReason) && initialOrderNo == null);
        PeriodWindow invoiceLinesWindow = extractImmutableInvoiceLinePeriod(invoice);
        boolean needsPeriodFallback = "invoice.paid".equals(eventType) && invoiceLinesWindow.end() == null;
        if (isRelevantInvoice && resolvedSub == null && subId != null && (needsSubMetadata || needsPeriodFallback)) {
            resolvedSub = subscriptionLookup.apply(subId);
        }
        if (resolvedSub != null && resolvedSub.getMetadata() != null) {
            // 逐键补全缺失 metadata，防止 invoiceMeta 非空但缺失单个键时丢弃回查结果。
            if (subNo == null) {
                subNo = blankToNull(resolvedSub.getMetadata().get("subscriptionNo"));
            }
            if (initialOrderNo == null) {
                initialOrderNo = blankToNull(resolvedSub.getMetadata().get("initialOrderNo"));
            }
        }

        GatewayWebhookAction action;
        String orderNo = null;
        Long paidAmountMinor = null;
        String currency = null;
        String tradeNo = null;
        String failureCode = null;
        String failureMessage = null;

        if ("invoice.paid".equals(eventType)) {
            if ("subscription_create".equalsIgnoreCase(billingReason)) {
                action = GatewayWebhookAction.PAID;
                orderNo = initialOrderNo;
                paidAmountMinor = invoice.getAmountPaid();
                currency = upperOrNull(invoice.getCurrency());
                tradeNo = resolveCanonicalInvoiceTradeNo(invoice);
            } else if ("subscription_cycle".equalsIgnoreCase(billingReason)) {
                action = GatewayWebhookAction.SUBSCRIPTION_RENEWAL_PAID;
                paidAmountMinor = invoice.getAmountPaid();
                currency = upperOrNull(invoice.getCurrency());
                tradeNo = resolveCanonicalInvoiceTradeNo(invoice);
            } else {
                action = GatewayWebhookAction.IGNORED;
            }
        } else if ("invoice.payment_failed".equals(eventType)) {
            if ("subscription_cycle".equalsIgnoreCase(billingReason)) {
                action = GatewayWebhookAction.SUBSCRIPTION_RENEWAL_FAILED;
                StripeError error = invoice.getLastFinalizationError();
                failureCode = error != null && hasText(error.getDeclineCode()) ? error.getDeclineCode()
                        : (error != null && hasText(error.getCode()) ? error.getCode() : "STRIPE_PAYMENT_FAILED");
                failureMessage = error != null && hasText(error.getMessage())
                        ? truncate(error.getMessage(), 120) : "银行卡自动扣款失败";
            } else {
                // subscription_create 首次结账失败仍处于结账流，绝不触发宽限期重试。
                action = GatewayWebhookAction.IGNORED;
            }
        } else {
            action = GatewayWebhookAction.IGNORED;
        }

        PeriodWindow window = resolveInvoicePeriod(invoice, resolvedSub);
        LocalDateTime paidAt = resolveInvoicePaidAt(invoice);
        if (paidAt == null) {
            paidAt = epochToShanghai(event.getCreated());
        }

        GatewaySubscriptionWebhookData subData = new GatewaySubscriptionWebhookData(
                subNo,
                subId,
                customerId,
                invoiceId,
                billingReason,
                window.start(),
                window.end(),
                resolvedSub == null ? null : resolvedSub.getCancelAtPeriodEnd(),
                resolvedSub == null ? null : blankToNull(resolvedSub.getStatus()),
                failureCode,
                failureMessage);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("eventType", eventType);
        summary.put("invoiceId", invoiceId);
        summary.put("subscriptionId", subId);
        summary.put("subscriptionNo", subNo);
        summary.put("billingReason", billingReason);
        summary.put("amountPaid", invoice.getAmountPaid());
        summary.put("currency", invoice.getCurrency());
        summary.put("status", invoice.getStatus());

        return new GatewayWebhookEvent(
                event.getId(),
                eventType,
                action,
                orderNo,
                invoiceId,
                tradeNo,
                paidAmountMinor,
                currency,
                paidAt,
                JSON.toJSONString(summary),
                subData);
    }

    private static GatewayWebhookEvent normalizeSubscriptionEvent(Event event, Subscription sub) {
        String eventType = event.getType();
        String providerStatus = blankToNull(sub.getStatus());
        GatewayWebhookAction action;
        if ("customer.subscription.deleted".equals(eventType)) {
            action = GatewayWebhookAction.SUBSCRIPTION_DELETED;
        } else if ("customer.subscription.updated".equals(eventType)) {
            // Stripe 立即取消订阅的 updated 事件携带 status=canceled/incomplete_expired，必须归一为 SUBSCRIPTION_DELETED。
            if ("canceled".equalsIgnoreCase(providerStatus) || "incomplete_expired".equalsIgnoreCase(providerStatus)) {
                action = GatewayWebhookAction.SUBSCRIPTION_DELETED;
            } else {
                action = GatewayWebhookAction.SUBSCRIPTION_UPDATED;
            }
        } else {
            action = GatewayWebhookAction.IGNORED;
        }
        Boolean cancelAtPeriodEndReverted = detectCancelAtPeriodEndReverted(event, sub);
        String subNo = sub.getMetadata() == null ? null : blankToNull(sub.getMetadata().get("subscriptionNo"));
        GatewaySubscriptionWebhookData subData = new GatewaySubscriptionWebhookData(
                subNo,
                blankToNull(sub.getId()),
                blankToNull(sub.getCustomer()),
                blankToNull(sub.getLatestInvoice()),
                null,
                epochToShanghai(sub.getCurrentPeriodStart()),
                epochToShanghai(sub.getCurrentPeriodEnd()),
                sub.getCancelAtPeriodEnd(),
                providerStatus,
                null,
                null,
                cancelAtPeriodEndReverted);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("eventType", eventType);
        summary.put("subscriptionId", sub.getId());
        summary.put("subscriptionNo", subNo);
        summary.put("status", providerStatus);
        summary.put("cancelAtPeriodEnd", sub.getCancelAtPeriodEnd());
        summary.put("cancelAtPeriodEndReverted", cancelAtPeriodEndReverted);

        return new GatewayWebhookEvent(
                event.getId(),
                eventType,
                action,
                null,
                blankToNull(sub.getId()),
                null,
                null,
                null,
                epochToShanghai(event.getCreated()),
                JSON.toJSONString(summary),
                subData);
    }

    private static Boolean detectCancelAtPeriodEndReverted(Event event, Subscription sub) {
        if (event == null || sub == null || !Boolean.FALSE.equals(sub.getCancelAtPeriodEnd())) {
            return Boolean.FALSE;
        }
        Event.Data data = event.getData();
        if (data == null || data.getPreviousAttributes() == null) {
            return Boolean.FALSE;
        }
        Object prevValue = data.getPreviousAttributes().get("cancel_at_period_end");
        return Boolean.TRUE.equals(prevValue) ? Boolean.TRUE : Boolean.FALSE;
    }

    static GatewayWebhookAction mapStripeEventToAction(String eventType, String paymentStatus) {
        if ("checkout.session.completed".equals(eventType)) {
            return "paid".equalsIgnoreCase(paymentStatus)
                    ? GatewayWebhookAction.PAID : GatewayWebhookAction.IGNORED;
        }
        if ("checkout.session.async_payment_succeeded".equals(eventType)) {
            return GatewayWebhookAction.PAID;
        }
        if ("checkout.session.expired".equals(eventType)
                || "checkout.session.async_payment_failed".equals(eventType)) {
            return GatewayWebhookAction.CLOSED;
        }
        return GatewayWebhookAction.IGNORED;
    }

    static GatewayOrderQueryResult toQueryResult(Session session) {
        String status = session.getStatus();
        String paymentStatus = session.getPaymentStatus();
        String subId = blankToNull(session.getSubscription());
        String customerId = blankToNull(session.getCustomer());
        String invoiceId = blankToNull(session.getInvoice());
        Invoice invoice = session.getInvoiceObject();
        Subscription sub = session.getSubscriptionObject();
        PeriodWindow window = resolvePeriodFromSubOrInvoice(sub, invoice);

        if ("paid".equalsIgnoreCase(paymentStatus)) {
            String tradeNo = blankToNull(session.getPaymentIntent());
            if (tradeNo == null && invoice != null) {
                tradeNo = resolveCanonicalInvoiceTradeNo(invoice);
            }
            if (tradeNo == null) {
                tradeNo = invoiceId != null ? invoiceId : blankToNull(session.getId());
            }
            String curr = upperOrNull(session.getCurrency());
            LocalDateTime paidAt = epochToShanghai(session.getCreated());
            return new GatewayOrderQueryResult(
                    GatewayPaymentState.PAID, tradeNo, session.getAmountTotal(), curr, paidAt,
                    status + ":" + paymentStatus,
                    subId, customerId, invoiceId, window.start(), window.end());
        }
        if ("expired".equalsIgnoreCase(status)) {
            return new GatewayOrderQueryResult(
                    GatewayPaymentState.CLOSED, null, null, null, null, status + ":" + paymentStatus,
                    subId, customerId, invoiceId, null, null);
        }
        return new GatewayOrderQueryResult(
                GatewayPaymentState.PENDING, null, null, null, null, status + ":" + paymentStatus,
                subId, customerId, invoiceId, window.start(), window.end());
    }

    static GatewayAgreementQueryResult mapSubscriptionAgreement(Subscription sub) {
        String status = blankToNull(sub.getStatus());
        GatewayAgreementQueryResult.AgreementState state;
        if ("canceled".equalsIgnoreCase(status) || "incomplete_expired".equalsIgnoreCase(status)) {
            state = GatewayAgreementQueryResult.AgreementState.CANCELED;
        } else if (("active".equalsIgnoreCase(status) || "trialing".equalsIgnoreCase(status))
                && Boolean.TRUE.equals(sub.getCancelAtPeriodEnd())) {
            state = GatewayAgreementQueryResult.AgreementState.CANCELED_AT_PERIOD_END;
        } else if ("active".equalsIgnoreCase(status) || "trialing".equalsIgnoreCase(status)) {
            state = GatewayAgreementQueryResult.AgreementState.ACTIVE;
        } else if ("past_due".equalsIgnoreCase(status) || "unpaid".equalsIgnoreCase(status)) {
            state = GatewayAgreementQueryResult.AgreementState.PAST_DUE;
        } else {
            state = GatewayAgreementQueryResult.AgreementState.NOT_FOUND;
        }
        return new GatewayAgreementQueryResult(
                state,
                blankToNull(sub.getId()),
                blankToNull(sub.getCustomer()),
                blankToNull(sub.getLatestInvoice()),
                epochToShanghai(sub.getCurrentPeriodStart()),
                epochToShanghai(sub.getCurrentPeriodEnd()),
                status);
    }

    static String resolveCanonicalInvoiceTradeNo(Invoice invoice) {
        if (invoice == null) {
            return null;
        }
        String pi = blankToNull(invoice.getPaymentIntent());
        if (pi != null) {
            return pi;
        }
        String ch = blankToNull(invoice.getCharge());
        if (ch != null) {
            return ch;
        }
        return blankToNull(invoice.getId());
    }

    private static PeriodWindow resolvePeriodFromSubOrInvoice(Subscription sub, Invoice invoice) {
        if (sub != null && sub.getCurrentPeriodEnd() != null) {
            return new PeriodWindow(
                    epochToShanghai(sub.getCurrentPeriodStart()),
                    epochToShanghai(sub.getCurrentPeriodEnd()));
        }
        return resolveInvoicePeriod(invoice, sub);
    }

    private static PeriodWindow extractImmutableInvoiceLinePeriod(Invoice invoice) {
        if (invoice != null && invoice.getLines() != null && invoice.getLines().getData() != null) {
            List<InvoiceLineItem> lines = invoice.getLines().getData();
            for (InvoiceLineItem line : lines) {
                if (line != null && line.getPeriod() != null && line.getPeriod().getEnd() != null) {
                    return new PeriodWindow(
                            epochToShanghai(line.getPeriod().getStart()),
                            epochToShanghai(line.getPeriod().getEnd()));
                }
            }
        }
        return new PeriodWindow(null, null);
    }

    private static PeriodWindow resolveInvoicePeriod(Invoice invoice, Subscription sub) {
        // 优先使用发票行不可变周期，避免延迟到达的 Webhook 读取到已推进的下个实时订阅周期发生漂移。
        PeriodWindow lineWindow = extractImmutableInvoiceLinePeriod(invoice);
        if (lineWindow.end() != null) {
            return lineWindow;
        }
        if (sub != null && sub.getCurrentPeriodEnd() != null) {
            return new PeriodWindow(
                    epochToShanghai(sub.getCurrentPeriodStart()),
                    epochToShanghai(sub.getCurrentPeriodEnd()));
        }
        if (invoice != null) {
            return new PeriodWindow(
                    epochToShanghai(invoice.getPeriodStart()),
                    epochToShanghai(invoice.getPeriodEnd()));
        }
        return new PeriodWindow(null, null);
    }

    private static LocalDateTime resolveInvoicePaidAt(Invoice invoice) {
        if (invoice == null) {
            return null;
        }
        if (invoice.getStatusTransitions() != null && invoice.getStatusTransitions().getPaidAt() != null) {
            return epochToShanghai(invoice.getStatusTransitions().getPaidAt());
        }
        return epochToShanghai(invoice.getCreated());
    }

    private static LocalDateTime epochToShanghai(Long epochSeconds) {
        if (epochSeconds == null) {
            return null;
        }
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), SHANGHAI);
    }

    private static String resolveOrderNo(Session session) {
        String ref = blankToNull(session.getClientReferenceId());
        String meta = session.getMetadata() == null ? null : blankToNull(session.getMetadata().get("orderNo"));
        if (ref != null && meta != null && !Objects.equals(ref, meta)) {
            throw new WebhookVerificationException(400, "ORDER_NO_MISMATCH", "Stripe 会话订单号元数据不一致");
        }
        return ref != null ? ref : meta;
    }

    private StripeClient client() {
        StripeClient local = cachedClient;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (cachedClient == null) {
                cachedClient = buildClient();
            }
            return cachedClient;
        }
    }

    private StripeClient buildClient() {
        BillingProperties.Stripe cfg = properties.getProviders().getStripe();
        String apiBase = BillingProperties.normalizeHttpBaseUrl(
                cfg.getApiBaseUrl(), "verse.billing.providers.stripe.api-base-url");
        StripeClient.StripeClientBuilder builder = StripeClient.builder()
                .setApiKey(cfg.getApiKey().trim())
                .setApiBase(apiBase)
                .setConnectTimeout(Math.toIntExact(properties.getConnectTimeout().toMillis()))
                .setReadTimeout(Math.toIntExact(properties.getReadTimeout().toMillis()))
                .setMaxNetworkRetries(0);
        URI proxyUri = validateProxyIfPresent();
        if (proxyUri != null) {
            Proxy.Type type = "http".equalsIgnoreCase(proxyUri.getScheme()) ? Proxy.Type.HTTP : Proxy.Type.SOCKS;
            builder.setConnectionProxy(new Proxy(type, new InetSocketAddress(proxyUri.getHost(), proxyUri.getPort())));
        }
        return builder.build();
    }

    final URI validateProxyIfPresent() {
        String proxyUrl = properties.effectiveProxyUrl(properties.getProviders().getStripe().getProxyUrl());
        if (!hasText(proxyUrl)) {
            return null;
        }
        return BillingProperties.parseValidatedProxyUri(proxyUrl, true);
    }

    private static String upperOrNull(String value) {
        return hasText(value) ? value.trim().toUpperCase(Locale.ROOT) : null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String blankToNull(String value) {
        return hasText(value) ? value.trim() : null;
    }
}
