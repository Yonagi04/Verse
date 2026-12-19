package com.yonagi.verse.modules.billing.infra.provider;

import com.alibaba.fastjson2.JSON;
import com.stripe.StripeClient;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.CardException;
import com.stripe.exception.IdempotencyException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.RateLimitException;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.exception.StripeException;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Refund;
import com.stripe.model.StripeCollection;
import com.stripe.model.StripeObject;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.net.Webhook;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.RefundListParams;
import com.stripe.param.checkout.SessionCreateParams;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCloseOutcome;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundQueryCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAck;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.domain.gateway.WebhookVerificationException;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Stripe Checkout 支付适配器（纯配置驱动、线程安全实例级 {@link StripeClient}，代码层零环境感知）。
 */
@Slf4j
@Component
public class StripePaymentGateway implements PaymentGateway {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String CONTENT_TYPE_JSON = "application/json;charset=UTF-8";
    private static final String HEADER_SIGNATURE = "stripe-signature";
    private static final long MIN_STRIPE_EXPIRY_MINUTES = 33L;

    private final BillingProperties properties;
    private volatile StripeClient cachedClient;

    public StripePaymentGateway(BillingProperties properties) {
        this.properties = properties;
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
        return normalizeStripeEvent(event);
    }

    @Override
    public GatewayOrderQueryResult queryOrder(String orderNo, String providerSessionId, String providerTradeNo) {
        if (!hasText(providerSessionId)) {
            return new GatewayOrderQueryResult(GatewayPaymentState.NOT_FOUND, null, null, null, null, "NO_SESSION_ID");
        }
        try {
            Session session = client().checkout().sessions().retrieve(providerSessionId.trim());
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
        }
        String lookupSessionId = (candidate != null && candidate.startsWith("cs_"))
                ? candidate : blankToNull(sessionId);
        if (lookupSessionId == null || !lookupSessionId.startsWith("cs_")) {
            return null;
        }
        try {
            Session session = client().checkout().sessions().retrieve(lookupSessionId);
            String paymentIntent = session == null ? null : blankToNull(session.getPaymentIntent());
            if (paymentIntent != null && paymentIntent.startsWith("pi_")) {
                return new StripeRefundTarget(paymentIntent, false);
            }
            return null;
        } catch (StripeException ex) {
            throw new ServerException("解析 Stripe 支付流水失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private record StripeRefundTarget(String id, boolean isCharge) {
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

    /** 计算 Stripe Checkout 过期时间戳：确保严格大于 1800 秒硬门槛（至少 33 分钟余量）。 */
    static long computeStripeExpiresAtEpochSeconds(LocalDateTime localExpiresAt, Instant now) {
        long minEpoch = now.plusSeconds(MIN_STRIPE_EXPIRY_MINUTES * 60L).getEpochSecond();
        if (localExpiresAt == null) {
            return minEpoch;
        }
        long desiredEpoch = localExpiresAt.atZone(SHANGHAI).toEpochSecond();
        return Math.max(desiredEpoch, minEpoch);
    }

    /** 将已验签的 Stripe Event 归一化为领域事件（独立包可见以便单测直接覆盖）。 */
    static GatewayWebhookEvent normalizeStripeEvent(Event event) {
        String eventId = event.getId();
        String eventType = event.getType();
        if (!hasText(eventId) || !hasText(eventType)) {
            throw new WebhookVerificationException(400, "MISSING_EVENT_FIELDS", "Stripe 事件缺少 id 或 type");
        }
        Session session = extractSession(event);
        if (session == null) {
            return new GatewayWebhookEvent(
                    eventId, eventType, GatewayWebhookAction.IGNORED,
                    null, null, null, null, null, null,
                    JSON.toJSONString(Map.of("eventType", eventType)));
        }

        String orderNo = resolveOrderNo(session);
        String paymentStatus = session.getPaymentStatus();
        String tradeNo = blankToNull(session.getPaymentIntent());
        if (tradeNo == null) {
            tradeNo = blankToNull(session.getId());
        }

        GatewayWebhookAction action = mapStripeEventToAction(eventType, paymentStatus);
        Long paidAmountMinor = action == GatewayWebhookAction.PAID ? session.getAmountTotal() : null;
        String currency = action == GatewayWebhookAction.PAID && hasText(session.getCurrency())
                ? session.getCurrency().trim().toUpperCase(Locale.ROOT) : null;
        LocalDateTime paidAt = event.getCreated() == null ? null
                : LocalDateTime.ofInstant(Instant.ofEpochSecond(event.getCreated()), SHANGHAI);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("eventType", eventType);
        summary.put("sessionId", session.getId());
        summary.put("orderNo", orderNo);
        summary.put("paymentStatus", paymentStatus);
        summary.put("amountTotal", session.getAmountTotal());
        summary.put("currency", session.getCurrency());

        return new GatewayWebhookEvent(
                eventId,
                eventType,
                action,
                orderNo,
                blankToNull(session.getId()),
                tradeNo,
                paidAmountMinor,
                currency,
                paidAt,
                JSON.toJSONString(summary));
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
        if ("paid".equalsIgnoreCase(paymentStatus)) {
            String tradeNo = blankToNull(session.getPaymentIntent());
            if (tradeNo == null) {
                tradeNo = blankToNull(session.getId());
            }
            String curr = hasText(session.getCurrency())
                    ? session.getCurrency().trim().toUpperCase(Locale.ROOT) : null;
            LocalDateTime paidAt = session.getCreated() == null ? null
                    : LocalDateTime.ofInstant(Instant.ofEpochSecond(session.getCreated()), SHANGHAI);
            return new GatewayOrderQueryResult(
                    GatewayPaymentState.PAID, tradeNo, session.getAmountTotal(), curr, paidAt,
                    status + ":" + paymentStatus);
        }
        if ("expired".equalsIgnoreCase(status)) {
            return new GatewayOrderQueryResult(
                    GatewayPaymentState.CLOSED, null, null, null, null, status + ":" + paymentStatus);
        }
        return new GatewayOrderQueryResult(
                GatewayPaymentState.PENDING, null, null, null, null, status + ":" + paymentStatus);
    }

    private static Session extractSession(Event event) {
        EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        if (deserializer == null) {
            return null;
        }
        StripeObject obj = deserializer.getObject().orElse(null);
        return obj instanceof Session session ? session : null;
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

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String blankToNull(String value) {
        return hasText(value) ? value.trim() : null;
    }
}
