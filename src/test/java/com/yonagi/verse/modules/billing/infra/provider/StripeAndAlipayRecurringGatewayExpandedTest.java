package com.yonagi.verse.modules.billing.infra.provider;

import com.alipay.api.AlipayApiException;
import com.alipay.api.AlipayClient;
import com.alipay.api.request.AlipayTradePayRequest;
import com.alipay.api.request.AlipayUserAgreementPageSignRequest;
import com.alipay.api.request.AlipayUserAgreementQueryRequest;
import com.alipay.api.request.AlipayUserAgreementUnsignRequest;
import com.alipay.api.response.AlipayTradePayResponse;
import com.alipay.api.response.AlipayUserAgreementPageSignResponse;
import com.alipay.api.response.AlipayUserAgreementQueryResponse;
import com.alipay.api.response.AlipayUserAgreementUnsignResponse;
import com.stripe.StripeClient;
import com.stripe.exception.ApiException;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.CardException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.RateLimitException;
import com.stripe.model.Coupon;
import com.stripe.model.Customer;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.InvoiceLineItemCollection;
import com.stripe.model.Refund;
import com.stripe.model.StripeError;
import com.stripe.model.Subscription;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.CouponCreateParams;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.InvoicePayParams;
import com.stripe.param.InvoiceRetrieveParams;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.SubscriptionCancelParams;
import com.stripe.param.SubscriptionUpdateParams;
import com.stripe.param.checkout.SessionCreateParams;
import com.stripe.param.checkout.SessionRetrieveParams;
import com.stripe.service.BillingPortalService;
import com.stripe.service.CheckoutService;
import com.stripe.service.CouponService;
import com.stripe.service.CustomerService;
import com.stripe.service.InvoiceService;
import com.stripe.service.RefundService;
import com.stripe.service.SubscriptionService;
import com.stripe.service.checkout.SessionService;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingRemoteUnbindMode;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayAgreementQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayInvoiceQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 补齐 {@link StripePaymentGateway} 与 {@link AlipayPaymentGateway} 周期扣款、异常分类、Coupon 自愈与 Webhook 归一全分支。
 */
class StripeAndAlipayRecurringGatewayExpandedTest {

    private BillingProperties props;
    private StripeClient stripeClient;
    private CustomerService customerSvc;
    private CouponService couponSvc;
    private SessionService sessionSvc;
    private InvoiceService invoiceSvc;
    private SubscriptionService subSvc;
    private RefundService refundSvc;
    private com.stripe.service.billingportal.SessionService portalSessionSvc;
    private StripePaymentGateway stripeGw;

    @BeforeEach
    void setUp() {
        props = new BillingProperties();
        props.setEnabled(true);
        props.getAutoRenew().setEnabled(true);
        BillingProperties.Stripe sCfg = props.getProviders().getStripe();
        sCfg.setEnabled(true);
        sCfg.setAutoRenewEnabled(true);
        sCfg.setApiKey("sk_test_123");
        sCfg.setWebhookSecret("whsec_test_123");

        stripeClient = mock(StripeClient.class);
        customerSvc = mock(CustomerService.class);
        couponSvc = mock(CouponService.class);
        CheckoutService checkoutSvc = mock(CheckoutService.class);
        sessionSvc = mock(SessionService.class);
        invoiceSvc = mock(InvoiceService.class);
        subSvc = mock(SubscriptionService.class);
        refundSvc = mock(RefundService.class);
        BillingPortalService portalSvc = mock(BillingPortalService.class);
        portalSessionSvc = mock(com.stripe.service.billingportal.SessionService.class);

        when(stripeClient.customers()).thenReturn(customerSvc);
        when(stripeClient.coupons()).thenReturn(couponSvc);
        when(stripeClient.checkout()).thenReturn(checkoutSvc);
        when(checkoutSvc.sessions()).thenReturn(sessionSvc);
        when(stripeClient.invoices()).thenReturn(invoiceSvc);
        when(stripeClient.subscriptions()).thenReturn(subSvc);
        when(stripeClient.refunds()).thenReturn(refundSvc);
        when(stripeClient.billingPortal()).thenReturn(portalSvc);
        when(portalSvc.sessions()).thenReturn(portalSessionSvc);

        stripeGw = new StripePaymentGateway(props, stripeClient);
    }

    @Test
    void stripeCheckoutCouponRecoveryCustomerErrorsAndPortalErrors() throws Exception {
        GatewaySubscriptionCheckoutCommand cmd = new GatewaySubscriptionCheckoutCommand(
                "BO_1", "SUB_1", 100L, 10L, "cus_existing", "Standard",
                BillingCurrency.USD, 3696L, 4200L, true, LocalDate.of(2026, 1, 15),
                LocalDateTime.of(2026, 1, 15, 11, 0),
                "https://app.example.com/r", "https://app.example.com/c", null, null);

        // 1. Coupon 校验：existing 不合规 / non-404 InvalidRequest / ApiException -> ServerException
        Coupon badCoupon = new Coupon();
        badCoupon.setValid(false);
        doReturn(badCoupon).when(couponSvc).retrieve("verse_auto_renew_12off_once");
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        doThrow(new InvalidRequestException("bad", null, "r", "invalid", 400, null))
                .when(couponSvc).retrieve("verse_auto_renew_12off_once");
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        doThrow(new ApiException("500", "r", "api_err", 500, null))
                .when(couponSvc).retrieve("verse_auto_renew_12off_once");
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        // 2. Coupon 404 -> create 命中 resource_already_exists -> 回查成功并缓存；create 抛其他异常 -> ServerException
        Coupon okCoupon = validCoupon();
        doThrow(new InvalidRequestException("not found", null, "r", "resource_missing", 404, null))
                .when(couponSvc).retrieve("verse_auto_renew_12off_once");
        doThrow(new InvalidRequestException("exists", null, "r", "resource_already_exists", 400, null))
                .when(couponSvc).create(any(CouponCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        doThrow(new InvalidRequestException("bad create", null, "r", "invalid", 400, null))
                .when(couponSvc).create(any(CouponCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        doThrow(new ApiException("500", "r", "api_err", 500, null))
                .when(couponSvc).create(any(CouponCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        // 3. 缓存 Coupon 后，sessions().create 遇 missing coupon -> 自愈清缓存重建后成功 + 重试失败 + 各类异常映射
        doReturn(okCoupon).when(couponSvc).retrieve("verse_auto_renew_12off_once");
        Session recovered = new Session();
        recovered.setId("cs_rec");
        recovered.setUrl("https://checkout.stripe.com/rec");
        doThrow(new InvalidRequestException("No such coupon: verse_auto_renew_12off_once",
                null, "r", "resource_missing", 400, null))
                .doReturn(recovered)
                .when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertEquals("cs_rec", stripeGw.createSubscriptionCheckout(cmd).providerSessionId());

        // 重试仍失败 -> ServerException
        doThrow(new InvalidRequestException("No such coupon", null, "r", "resource_missing", 400, null))
                .doThrow(new ApiException("retry fail", "r", "api", 500, null))
                .when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        // null session / RateLimit / 非 coupon InvalidRequest / Auth / ApiException
        doReturn(null).when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        doThrow(new RateLimitException("429", "r", "rl", null, 429, null))
                .when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        doThrow(new InvalidRequestException("bad param", null, "r", "param_invalid", 400, null))
                .when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertThrows(ClientException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        doThrow(new AuthenticationException("bad key", "r", "auth", 401))
                .when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertThrows(ClientException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        doThrow(new ApiException("502", "r", "api", 502, null))
                .when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(cmd));

        // 4. resolveOrCreateCustomer 错误分支（空结果 / InvalidRequest / ApiException）
        GatewaySubscriptionCheckoutCommand newCustCmd = new GatewaySubscriptionCheckoutCommand(
                "BO_2", "SUB_2", 100L, 10L, null, "Standard",
                BillingCurrency.USD, 4200L, 4200L, false, LocalDate.of(2026, 1, 15),
                LocalDateTime.of(2026, 1, 15, 11, 0),
                "https://app.example.com/r", "https://app.example.com/c", null, "k2");
        doReturn(null).when(customerSvc).create(any(CustomerCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(newCustCmd));
        doThrow(new InvalidRequestException("bad", null, "r", "inv", 400, null))
                .when(customerSvc).create(any(CustomerCreateParams.class), any(RequestOptions.class));
        assertThrows(ClientException.class, () -> stripeGw.createSubscriptionCheckout(newCustCmd));
        doThrow(new ApiException("500", "r", "api", 500, null))
                .when(customerSvc).create(any(CustomerCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> stripeGw.createSubscriptionCheckout(newCustCmd));

        // 5. createCustomerPortalUrl 错误分支
        assertThrows(ClientException.class, () -> stripeGw.createCustomerPortalUrl(" ", "https://a.com"));
        assertThrows(ClientException.class, () -> stripeGw.createCustomerPortalUrl("cus_1", " "));
        doReturn(null).when(portalSessionSvc).create(any(com.stripe.param.billingportal.SessionCreateParams.class));
        assertThrows(ServerException.class, () -> stripeGw.createCustomerPortalUrl("cus_1", "https://a.com"));
        doThrow(new RateLimitException("429", "r", "rl", null, 429, null))
                .when(portalSessionSvc).create(any(com.stripe.param.billingportal.SessionCreateParams.class));
        assertThrows(ServerException.class, () -> stripeGw.createCustomerPortalUrl("cus_1", "https://a.com"));
        doThrow(new InvalidRequestException("bad", null, "r", "inv", 400, null))
                .when(portalSessionSvc).create(any(com.stripe.param.billingportal.SessionCreateParams.class));
        assertThrows(ClientException.class, () -> stripeGw.createCustomerPortalUrl("cus_1", "https://a.com"));
        doThrow(new ApiException("500", "r", "api", 500, null))
                .when(portalSessionSvc).create(any(com.stripe.param.billingportal.SessionCreateParams.class));
        assertThrows(ServerException.class, () -> stripeGw.createCustomerPortalUrl("cus_1", "https://a.com"));
    }

    @Test
    void stripeAgreementInvoiceChargeUnbindRefundAndWebhookNormalizationBranches() throws Exception {
        // 1. queryAgreement 全状态与错误
        assertEquals(GatewayAgreementQueryResult.AgreementState.NOT_FOUND,
                stripeGw.queryAgreement("SUB_1", " ").state());
        doReturn(null).when(subSvc).retrieve("sub_null");
        assertEquals(GatewayAgreementQueryResult.AgreementState.NOT_FOUND,
                stripeGw.queryAgreement("SUB_1", "sub_null").state());

        for (Map.Entry<String, GatewayAgreementQueryResult.AgreementState> e : Map.of(
                "canceled", GatewayAgreementQueryResult.AgreementState.CANCELED,
                "incomplete_expired", GatewayAgreementQueryResult.AgreementState.CANCELED,
                "active", GatewayAgreementQueryResult.AgreementState.ACTIVE,
                "trialing", GatewayAgreementQueryResult.AgreementState.ACTIVE,
                "past_due", GatewayAgreementQueryResult.AgreementState.PAST_DUE,
                "unpaid", GatewayAgreementQueryResult.AgreementState.PAST_DUE,
                "incomplete", GatewayAgreementQueryResult.AgreementState.NOT_FOUND).entrySet()) {
            Subscription s = new Subscription();
            s.setId("sub_" + e.getKey());
            s.setStatus(e.getKey());
            s.setCancelAtPeriodEnd(false);
            doReturn(s).when(subSvc).retrieve("sub_" + e.getKey());
            assertEquals(e.getValue(), stripeGw.queryAgreement("SUB_1", "sub_" + e.getKey()).state());
        }
        Subscription capEnd = new Subscription();
        capEnd.setId("sub_cap");
        capEnd.setStatus("active");
        capEnd.setCancelAtPeriodEnd(true);
        capEnd.setCurrentPeriodStart(1768435200L);
        capEnd.setCurrentPeriodEnd(1771113600L);
        doReturn(capEnd).when(subSvc).retrieve("sub_cap");
        assertEquals(GatewayAgreementQueryResult.AgreementState.CANCELED_AT_PERIOD_END,
                stripeGw.queryAgreement("SUB_1", "sub_cap").state());

        doThrow(new InvalidRequestException("404", null, "r", "resource_missing", 404, null))
                .when(subSvc).retrieve("sub_404");
        assertEquals(GatewayAgreementQueryResult.AgreementState.NOT_FOUND,
                stripeGw.queryAgreement("SUB_1", "sub_404").state());
        doThrow(new InvalidRequestException("400", null, "r", "bad", 400, null)).when(subSvc).retrieve("sub_400");
        assertThrows(ServerException.class, () -> stripeGw.queryAgreement("SUB_1", "sub_400"));
        doThrow(new ApiException("500", "r", "api", 500, null)).when(subSvc).retrieve("sub_500");
        assertThrows(ServerException.class, () -> stripeGw.queryAgreement("SUB_1", "sub_500"));

        // 2. queryInvoice 全状态与错误
        assertEquals(GatewayInvoiceQueryResult.InvoiceState.NOT_FOUND, stripeGw.queryInvoice(" ").state());
        doReturn(null).when(invoiceSvc).retrieve("in_null");
        assertEquals(GatewayInvoiceQueryResult.InvoiceState.NOT_FOUND, stripeGw.queryInvoice("in_null").state());
        Invoice openInv = new Invoice();
        openInv.setId("in_open");
        openInv.setStatus("open");
        openInv.setCurrency("usd");
        doReturn(openInv).when(invoiceSvc).retrieve("in_open");
        assertEquals(GatewayInvoiceQueryResult.InvoiceState.OPEN, stripeGw.queryInvoice("in_open").state());
        Invoice voidInv = new Invoice();
        voidInv.setId("in_void");
        voidInv.setStatus("void");
        doReturn(voidInv).when(invoiceSvc).retrieve("in_void");
        assertEquals(GatewayInvoiceQueryResult.InvoiceState.CLOSED, stripeGw.queryInvoice("in_void").state());
        doThrow(new InvalidRequestException("404", null, "r", "resource_missing", 404, null))
                .when(invoiceSvc).retrieve("in_404");
        assertEquals(GatewayInvoiceQueryResult.InvoiceState.NOT_FOUND, stripeGw.queryInvoice("in_404").state());
        doThrow(new InvalidRequestException("400", null, "r", "bad", 400, null)).when(invoiceSvc).retrieve("in_400");
        assertThrows(ServerException.class, () -> stripeGw.queryInvoice("in_400"));
        doThrow(new ApiException("500", "r", "api", 500, null)).when(invoiceSvc).retrieve("in_500");
        assertThrows(ServerException.class, () -> stripeGw.queryInvoice("in_500"));

        // 3. chargeRecurring 缺失发票、未付、invoice_already_paid、invoice_void 与异常分类
        assertEquals(GatewayRecurringChargeResult.ChargeState.FAILED_PAYMENT, stripeGw.chargeRecurring(
                new GatewayRecurringChargeCommand(null, "SUB_1", "sub_1", " ", null,
                        BillingCurrency.USD, 4200L, null, "k0")).state());

        GatewayRecurringChargeCommand chargeCmd = new GatewayRecurringChargeCommand(
                null, "SUB_1", "sub_1", "in_x", null, BillingCurrency.USD, 4200L, null, "kx");
        doReturn(openInv).when(invoiceSvc).pay(eq("in_x"), any(InvoicePayParams.class), any(RequestOptions.class));
        assertEquals(GatewayRecurringChargeResult.ChargeState.FAILED_PAYMENT,
                stripeGw.chargeRecurring(chargeCmd).state());

        Invoice paidByCharge = new Invoice();
        paidByCharge.setId("in_x");
        paidByCharge.setStatus("paid");
        paidByCharge.setPaid(true);
        paidByCharge.setCharge("ch_1");
        paidByCharge.setAmountPaid(4200L);
        paidByCharge.setCurrency("usd");
        Invoice.StatusTransitions st = new Invoice.StatusTransitions();
        st.setPaidAt(1768435200L);
        paidByCharge.setStatusTransitions(st);
        InvoiceLineItem lineItem = new InvoiceLineItem();
        InvoiceLineItem.Period period = new InvoiceLineItem.Period();
        period.setStart(1768435200L);
        period.setEnd(1771113600L);
        lineItem.setPeriod(period);
        InvoiceLineItemCollection lines = new InvoiceLineItemCollection();
        lines.setData(List.of(lineItem));
        paidByCharge.setLines(lines);

        doThrow(new InvalidRequestException("Invoice is already paid", null, "r", "invoice_already_paid", 400, null))
                .when(invoiceSvc).pay(eq("in_x"), any(InvoicePayParams.class), any(RequestOptions.class));
        doReturn(paidByCharge).when(invoiceSvc).retrieve("in_x");
        GatewayRecurringChargeResult alreadyPaid = stripeGw.chargeRecurring(chargeCmd);
        assertEquals(GatewayRecurringChargeResult.ChargeState.PAID, alreadyPaid.state());
        assertEquals("ch_1", alreadyPaid.providerTradeNo());
        assertNotNull(alreadyPaid.periodEnd());

        doThrow(new ApiException("500", "r", "api", 500, null)).when(invoiceSvc).retrieve("in_x");
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNKNOWN_PENDING_QUERY,
                stripeGw.chargeRecurring(chargeCmd).state());

        // invoice is void -> 父订阅已取消 -> UNBOUND_ON_PROVIDER；父订阅活跃 -> FAILED_PAYMENT；查父订阅异常 -> UNKNOWN
        doThrow(new InvalidRequestException("Invoice is void", null, "r", "inv_void", 400, null))
                .when(invoiceSvc).pay(eq("in_x"), any(InvoicePayParams.class), any(RequestOptions.class));
        Subscription canceledSub = new Subscription();
        canceledSub.setId("sub_1");
        canceledSub.setStatus("canceled");
        doReturn(canceledSub).when(subSvc).retrieve("sub_1");
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNBOUND_ON_PROVIDER,
                stripeGw.chargeRecurring(chargeCmd).state());

        Subscription activeSub = new Subscription();
        activeSub.setId("sub_1");
        activeSub.setStatus("active");
        doReturn(activeSub).when(subSvc).retrieve("sub_1");
        assertEquals(GatewayRecurringChargeResult.ChargeState.FAILED_PAYMENT,
                stripeGw.chargeRecurring(chargeCmd).state());

        doThrow(new ApiException("500", "r", "api", 500, null)).when(subSvc).retrieve("sub_1");
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNKNOWN_PENDING_QUERY,
                stripeGw.chargeRecurring(chargeCmd).state());

        doThrow(new InvalidRequestException("other", null, "r", "bad", 400, null))
                .when(invoiceSvc).pay(eq("in_x"), any(InvoicePayParams.class), any(RequestOptions.class));
        assertEquals(GatewayRecurringChargeResult.ChargeState.FAILED_PAYMENT,
                stripeGw.chargeRecurring(chargeCmd).state());

        doThrow(new ApiException("503", "r", "api", 503, null))
                .when(invoiceSvc).pay(eq("in_x"), any(InvoicePayParams.class), any(RequestOptions.class));
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNKNOWN_PENDING_QUERY,
                stripeGw.chargeRecurring(chargeCmd).state());

        // 4. unbindSubscription 全异常路径
        assertEquals(GatewayUnbindResult.UnbindState.ALREADY_UNBOUND, stripeGw.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", " ", null, null, null)).state());

        doThrow(new RateLimitException("429", "r", "rl", null, 429, null))
                .when(subSvc).cancel(eq("sub_rl"), any(SubscriptionCancelParams.class), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.RETRYABLE_ERROR, stripeGw.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_rl", null, BillingRemoteUnbindMode.IMMEDIATE, null)).state());

        doThrow(new InvalidRequestException("bad", null, "r", "other", 400, null))
                .when(subSvc).cancel(eq("sub_bad"), any(SubscriptionCancelParams.class), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.RETRYABLE_ERROR, stripeGw.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_bad", null, BillingRemoteUnbindMode.IMMEDIATE, "k")).state());

        // cancel 已取消 + voidInvoice 遇 InvalidRequest 忽略；遇 RateLimit 转 RETRYABLE_ERROR
        doThrow(new InvalidRequestException("Subscription is already canceled", null, "r", "invalid", 400, null))
                .when(subSvc).cancel(eq("sub_can"), any(SubscriptionCancelParams.class), any(RequestOptions.class));
        doThrow(new InvalidRequestException("already void", null, "r", "inv", 400, null))
                .when(invoiceSvc).voidInvoice(eq("in_v1"), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.ALREADY_UNBOUND, stripeGw.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_can", "in_v1", BillingRemoteUnbindMode.IMMEDIATE, "k")).state());

        doThrow(new RateLimitException("429", "r", "rl", null, 429, null))
                .when(invoiceSvc).voidInvoice(eq("in_v2"), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.RETRYABLE_ERROR, stripeGw.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_can", "in_v2", BillingRemoteUnbindMode.IMMEDIATE, "k")).state());

        doThrow(new RateLimitException("429", "r", "rl", null, 429, null))
                .when(subSvc).update(eq("sub_u1"), any(SubscriptionUpdateParams.class), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.RETRYABLE_ERROR, stripeGw.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_u1", null, BillingRemoteUnbindMode.AT_PERIOD_END, "k")).state());

        doThrow(new InvalidRequestException("no such subscription", null, "r", "inv", 400, null))
                .when(subSvc).update(eq("sub_u2"), any(SubscriptionUpdateParams.class), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.ALREADY_UNBOUND, stripeGw.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_u2", null, BillingRemoteUnbindMode.AT_PERIOD_END, "k")).state());

        doThrow(new InvalidRequestException("other", null, "r", "other", 400, null))
                .when(subSvc).update(eq("sub_u3"), any(SubscriptionUpdateParams.class), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.RETRYABLE_ERROR, stripeGw.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_u3", null, BillingRemoteUnbindMode.AT_PERIOD_END, "k")).state());

        doThrow(new ApiException("500", "r", "api", 500, null))
                .when(subSvc).update(eq("sub_u4"), any(SubscriptionUpdateParams.class), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.RETRYABLE_ERROR, stripeGw.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_u4", null, BillingRemoteUnbindMode.AT_PERIOD_END, "k")).state());

        // 5. refundOrder 通过 cs_ 会话展开 invoice(charge) 解析退款目标
        Session refundSess = new Session();
        refundSess.setId("cs_ref");
        Invoice chInv = new Invoice();
        chInv.setId("in_ch");
        chInv.setCharge("ch_ref_1");
        refundSess.setInvoiceObject(chInv);
        doReturn(refundSess).when(sessionSvc).retrieve(eq("cs_ref"), any(SessionRetrieveParams.class));
        Refund okRef = new Refund();
        okRef.setId("re_ch");
        okRef.setStatus("succeeded");
        okRef.setAmount(4200L);
        doReturn(okRef).when(refundSvc).create(any(RefundCreateParams.class), any(RequestOptions.class));
        assertEquals(GatewayRefundState.SUCCEEDED, stripeGw.refundOrder(new GatewayRefundCommand(
                "BO_R", "cs_ref", null, "BR_R", BillingCurrency.USD, 4200L, "TEST")).state());

        // 6. normalizeStripeEvent：Session/Invoice 补查与未知对象忽略
        Session subSess = new Session();
        subSess.setId("cs_sub_ev");
        subSess.setMode("subscription");
        subSess.setPaymentStatus("paid");
        subSess.setSubscription("sub_ev");
        subSess.setCustomer("cus_ev");
        subSess.setInvoice("in_ev");
        subSess.setAmountTotal(3696L);
        subSess.setCurrency("usd");
        subSess.setMetadata(Map.of("orderNo", "BO_EV", "subscriptionNo", "SUB_EV"));
        Event sessEvt = mockEvent("e_sess", "checkout.session.completed", subSess);
        Invoice enrichedInv = new Invoice();
        enrichedInv.setId("in_ev");
        enrichedInv.setPaymentIntent("pi_ev");
        Subscription enrichedSub = new Subscription();
        enrichedSub.setId("sub_ev");
        enrichedSub.setStatus("active");
        enrichedSub.setCurrentPeriodStart(1768435200L);
        enrichedSub.setCurrentPeriodEnd(1771113600L);
        enrichedSub.setMetadata(Map.of("subscriptionNo", "SUB_EV", "initialOrderNo", "BO_EV"));
        GatewayWebhookEvent normSess = StripePaymentGateway.normalizeStripeEvent(
                sessEvt, id -> enrichedInv, id -> enrichedSub);
        assertEquals(GatewayWebhookAction.PAID, normSess.action());
        assertEquals("pi_ev", normSess.providerTradeNo());
        assertNotNull(normSess.subscriptionData().periodEnd());

        // invoice.paid(subscription_create) 缺失 metadata 经 subscriptionLookup 逐键补全
        Invoice createInv = new Invoice();
        createInv.setId("in_cr");
        createInv.setBillingReason("subscription_create");
        createInv.setSubscription("sub_ev");
        createInv.setAmountPaid(3696L);
        createInv.setCurrency("usd");
        Event crInvEvt = mockEvent("e_cr", "invoice.paid", createInv);
        GatewayWebhookEvent normCr = StripePaymentGateway.normalizeStripeEvent(
                crInvEvt, id -> null, id -> enrichedSub);
        assertEquals(GatewayWebhookAction.PAID, normCr.action());
        assertEquals("BO_EV", normCr.orderNo());
        assertEquals("SUB_EV", normCr.subscriptionData().subscriptionNo());
        assertEquals("in_cr", normCr.providerTradeNo());

        // invoice.payment_failed(subscription_cycle) 带 lastFinalizationError；其他 billingReason -> IGNORED
        Invoice failInv = new Invoice();
        failInv.setId("in_fail");
        failInv.setBillingReason("subscription_cycle");
        StripeError err = new StripeError();
        err.setDeclineCode("insufficient_funds");
        err.setMessage("Your card has insufficient funds.");
        failInv.setLastFinalizationError(err);
        GatewayWebhookEvent normFail = StripePaymentGateway.normalizeStripeEvent(
                mockEvent("e_f", "invoice.payment_failed", failInv));
        assertEquals("insufficient_funds", normFail.subscriptionData().failureCode());

        createInv.setBillingReason("manual");
        assertEquals(GatewayWebhookAction.IGNORED,
                StripePaymentGateway.normalizeStripeEvent(mockEvent("e_m", "invoice.paid", createInv)).action());
        assertEquals(GatewayWebhookAction.IGNORED,
                StripePaymentGateway.normalizeStripeEvent(mockEvent("e_u", "invoice.voided", createInv)).action());
        assertEquals(GatewayWebhookAction.IGNORED,
                StripePaymentGateway.normalizeStripeEvent(
                        mockEvent("e_c", "customer.created", new Customer())).action());
        assertNull(StripePaymentGateway.resolveCanonicalInvoiceTradeNo(null));
    }

    @Test
    void alipayRecurringErrorBranchesAndOpenIdFallback() throws Exception {
        BillingProperties aliProps = new BillingProperties();
        aliProps.setEnabled(true);
        aliProps.getAutoRenew().setEnabled(true);
        BillingProperties.Alipay cfg = aliProps.getProviders().getAlipay();
        cfg.setEnabled(true);
        cfg.setAutoRenewEnabled(true);
        cfg.setGatewayUrl("https://openapi.alipay.com/gateway.do");
        cfg.setAppId("2021000001");
        cfg.setPrivateKey("priv");
        cfg.setAlipayPublicKey("pub");

        AlipayClient client = mock(AlipayClient.class);
        AlipayPaymentGateway aliGw = new AlipayPaymentGateway(aliProps, client);

        // 1. createSubscriptionCheckout：空 body 失败与 AlipayApiException
        GatewaySubscriptionCheckoutCommand signCmd = new GatewaySubscriptionCheckoutCommand(
                "BO_A", "SUB_A", 100L, 10L, null, "标准版",
                BillingCurrency.CNY, 26312L, 29900L, true, LocalDate.of(2026, 2, 1),
                LocalDateTime.of(2026, 1, 30, 11, 0), "https://a/r", "https://a/c", "https://a/n", "k");
        AlipayUserAgreementPageSignResponse badResp = new AlipayUserAgreementPageSignResponse();
        badResp.setCode("40004");
        badResp.setSubCode("ERR");
        doReturn(badResp).when(client).pageExecute(any(AlipayUserAgreementPageSignRequest.class), eq("GET"));
        assertThrows(ClientException.class, () -> aliGw.createSubscriptionCheckout(signCmd));

        doThrow(new AlipayApiException("net")).when(client)
                .pageExecute(any(AlipayUserAgreementPageSignRequest.class), eq("GET"));
        assertThrows(ClientException.class, () -> aliGw.createSubscriptionCheckout(signCmd));

        // 2. normalizeVerifiedParams：alipay_open_id 回退、非 NORMAL 签约 -> IGNORED、unsign 无 status 默认 UNSIGN
        Map<String, String> signParams = new LinkedHashMap<>();
        signParams.put("app_id", "2021000001");
        signParams.put("notify_id", "n1");
        signParams.put("notify_type", "dut_user_sign");
        signParams.put("external_agreement_no", "SUB_A");
        signParams.put("agreement_no", "AGR_1");
        signParams.put("alipay_open_id", "OPEN_1");
        signParams.put("status", "TEMP");
        GatewayWebhookEvent ignoredSign = AlipayPaymentGateway.normalizeVerifiedParams(
                signParams, cfg, BillingCurrency.CNY);
        assertEquals(GatewayWebhookAction.IGNORED, ignoredSign.action());
        assertEquals("OPEN_1", ignoredSign.subscriptionData().providerCustomerId());

        Map<String, String> unsignParams = new LinkedHashMap<>();
        unsignParams.put("app_id", "2021000001");
        unsignParams.put("notify_id", "n2");
        unsignParams.put("notify_type", "dut_user_unsign");
        unsignParams.put("external_agreement_no", "SUB_A");
        unsignParams.put("agreement_no", "AGR_1");
        unsignParams.put("alipay_open_id", "OPEN_1");
        GatewayWebhookEvent unsign = AlipayPaymentGateway.normalizeVerifiedParams(
                unsignParams, cfg, BillingCurrency.CNY);
        assertEquals(GatewayWebhookAction.SUBSCRIPTION_DELETED, unsign.action());
        assertEquals("UNSIGN", unsign.subscriptionData().providerStatus());

        // 3. queryAgreement：agreementNo 路径、null、AlipayApiException、UNSIGN、TEMP、NOT_FOUND subCode、其他失败
        doReturn(null).when(client).execute(any(AlipayUserAgreementQueryRequest.class));
        assertThrows(ServerException.class, () -> aliGw.queryAgreement("SUB_A", "AGR_1"));

        doThrow(new AlipayApiException("net")).when(client).execute(any(AlipayUserAgreementQueryRequest.class));
        assertThrows(ServerException.class, () -> aliGw.queryAgreement("SUB_A", "AGR_1"));

        AlipayUserAgreementQueryResponse rUnbound = new AlipayUserAgreementQueryResponse();
        rUnbound.setCode("40004");
        rUnbound.setSubCode("USER_AGREEMENT_NOT_EXIST");
        assertEquals(GatewayAgreementQueryResult.AgreementState.NOT_FOUND,
                AlipayPaymentGateway.parseAgreementQueryResponse(rUnbound).state());

        AlipayUserAgreementQueryResponse rOtherErr = new AlipayUserAgreementQueryResponse();
        rOtherErr.setCode("40004");
        rOtherErr.setSubCode("OTHER_ERR");
        assertThrows(ServerException.class, () -> AlipayPaymentGateway.parseAgreementQueryResponse(rOtherErr));

        AlipayUserAgreementQueryResponse rUnsign = new AlipayUserAgreementQueryResponse();
        rUnsign.setCode("10000");
        rUnsign.setStatus("UNSIGN");
        rUnsign.setPrincipalOpenId("OPEN_2");
        GatewayAgreementQueryResult resUnsign = AlipayPaymentGateway.parseAgreementQueryResponse(rUnsign);
        assertEquals(GatewayAgreementQueryResult.AgreementState.CANCELED, resUnsign.state());
        assertEquals("OPEN_2", resUnsign.providerCustomerId());

        AlipayUserAgreementQueryResponse rTemp = new AlipayUserAgreementQueryResponse();
        rTemp.setCode("10000");
        rTemp.setStatus("TEMP");
        assertEquals(GatewayAgreementQueryResult.AgreementState.NOT_FOUND,
                AlipayPaymentGateway.parseAgreementQueryResponse(rTemp).state());

        // 4. chargeRecurring 异常与 classifyTradePayResponse 剩余分支
        GatewayRecurringChargeCommand cCmd = new GatewayRecurringChargeCommand(
                "BO_C", "SUB_A", "AGR_1", null, "自动续费", BillingCurrency.CNY, 29900L, null, "k");
        doThrow(new AlipayApiException("timeout")).when(client).execute(any(AlipayTradePayRequest.class));
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNKNOWN_PENDING_QUERY,
                aliGw.chargeRecurring(cCmd).state());
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNKNOWN_PENDING_QUERY,
                AlipayPaymentGateway.classifyTradePayResponse(null, cCmd, BillingCurrency.CNY).state());

        AlipayTradePayResponse sysErr = new AlipayTradePayResponse();
        sysErr.setCode("40004");
        sysErr.setSubCode("ACQ.SYSTEM_ERROR");
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNKNOWN_PENDING_QUERY,
                AlipayPaymentGateway.classifyTradePayResponse(sysErr, cCmd, BillingCurrency.CNY).state());

        AlipayTradePayResponse balErr = new AlipayTradePayResponse();
        balErr.setCode("40004");
        balErr.setSubCode("ACQ.BUYER_BALANCE_NOT_ENOUGH");
        assertEquals(GatewayRecurringChargeResult.ChargeState.FAILED_PAYMENT,
                AlipayPaymentGateway.classifyTradePayResponse(balErr, cCmd, BillingCurrency.CNY).state());

        // 5. unbindSubscription：externalAgreementNo / null / ALREADY_UNBOUND / 失败 / AlipayApiException
        GatewayUnbindCommand uCmd = new GatewayUnbindCommand(
                "SUB_A", null, null, BillingRemoteUnbindMode.IMMEDIATE, "k");
        doReturn(null).when(client).execute(any(AlipayUserAgreementUnsignRequest.class));
        assertEquals(GatewayUnbindResult.UnbindState.RETRYABLE_ERROR, aliGw.unbindSubscription(uCmd).state());

        AlipayUserAgreementUnsignResponse uAlready = new AlipayUserAgreementUnsignResponse();
        uAlready.setCode("40004");
        uAlready.setSubCode("USER_AGREEMENT_NOT_EXIST");
        doReturn(uAlready).when(client).execute(any(AlipayUserAgreementUnsignRequest.class));
        assertEquals(GatewayUnbindResult.UnbindState.ALREADY_UNBOUND, aliGw.unbindSubscription(uCmd).state());

        AlipayUserAgreementUnsignResponse uFail = new AlipayUserAgreementUnsignResponse();
        uFail.setCode("40004");
        uFail.setSubCode("SYSTEM_BUSY");
        doReturn(uFail).when(client).execute(any(AlipayUserAgreementUnsignRequest.class));
        assertEquals(GatewayUnbindResult.UnbindState.RETRYABLE_ERROR, aliGw.unbindSubscription(uCmd).state());

        doThrow(new AlipayApiException("net")).when(client).execute(any(AlipayUserAgreementUnsignRequest.class));
        assertEquals(GatewayUnbindResult.UnbindState.RETRYABLE_ERROR, aliGw.unbindSubscription(uCmd).state());

        // isCheckoutEnabled 配置开关分支
        cfg.setEnabled(false);
        assertFalse(aliGw.isAutoRenewEnabled());
    }

    @Test
    void stripeCoversCouponRaceWebhookEnrichmentAndSessionInvoiceRefundTargets() throws Exception {
        // 复用 @BeforeEach 的 props/stripeClient 与各子 service mock
        props.getProviders().getStripe().setWebhookSecret("whsec_test_enrich_secret");
        StripePaymentGateway gw = new StripePaymentGateway(props, stripeClient);

        // 1. Coupon 并发创建冲突 resource_already_exists -> 复查 retrieve 成功与嵌套异常；以及规格不合规拒绝
        GatewaySubscriptionCheckoutCommand cmd = new GatewaySubscriptionCheckoutCommand(
                "BO_C1", "SUB_C1", 100L, 10L, "cus_c1", "标准版",
                BillingCurrency.USD, 3696L, 4200L, true, null,
                LocalDateTime.of(2026, 2, 1, 10, 0),
                "https://a/r", "https://a/c", "https://a/n", "idem");
        doThrow(new InvalidRequestException("No such coupon: x", null, null, "resource_missing", 404, null))
                .doReturn(validCoupon())
                .when(couponSvc).retrieve(org.mockito.ArgumentMatchers.anyString());
        doThrow(new InvalidRequestException("already exists", null, null, "resource_already_exists", 400, null))
                .when(couponSvc).create(any(CouponCreateParams.class), any(RequestOptions.class));
        Session okSess = new Session();
        okSess.setId("cs_ok");
        okSess.setUrl("https://checkout.stripe.com/cs_ok");
        doReturn(okSess).when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertEquals("cs_ok", gw.createSubscriptionCheckout(cmd).providerSessionId());

        // 复查 retrieve 抛嵌套异常 -> 抛 ServerException
        StripePaymentGateway gw2 = new StripePaymentGateway(props, stripeClient);
        doThrow(new InvalidRequestException("No such coupon", null, null, "resource_missing", 404, null))
                .doThrow(new ApiException("net", "r", "err", 500, null))
                .when(couponSvc).retrieve(org.mockito.ArgumentMatchers.anyString());
        assertThrows(ServerException.class, () -> gw2.createSubscriptionCheckout(cmd));

        // 不合规 Coupon 规格（null / valid=false / 折扣不对 / duration 不对）
        StripePaymentGateway gw3 = new StripePaymentGateway(props, stripeClient);
        doReturn(null).when(couponSvc).retrieve(org.mockito.ArgumentMatchers.anyString());
        assertThrows(ServerException.class, () -> gw3.createSubscriptionCheckout(cmd));
        Coupon badPercent = validCoupon();
        badPercent.setPercentOff(BigDecimal.TEN);
        doReturn(badPercent).when(couponSvc).retrieve(org.mockito.ArgumentMatchers.anyString());
        assertThrows(ServerException.class, () -> gw3.createSubscriptionCheckout(cmd));
        Coupon badDur = validCoupon();
        badDur.setDuration("forever");
        doReturn(badDur).when(couponSvc).retrieve(org.mockito.ArgumentMatchers.anyString());
        assertThrows(ServerException.class, () -> gw3.createSubscriptionCheckout(cmd));

        // 2. parseAndVerifyWebhook 真实 HMAC 签名触发 lookupInvoiceForEnrichment 与 lookupSubscriptionForEnrichment
        String payload = "{\"id\":\"evt_enr_1\",\"object\":\"event\",\"api_version\":\""
                + com.stripe.Stripe.API_VERSION + "\",\"type\":\"checkout.session.completed\","
                + "\"created\":1768435200,\"data\":{\"object\":{\"id\":\"cs_e1\",\"object\":\"checkout.session\","
                + "\"mode\":\"subscription\",\"payment_status\":\"paid\",\"subscription\":\"sub_e1\","
                + "\"customer\":\"cus_e1\",\"invoice\":\"in_e1\",\"amount_total\":3696,\"currency\":\"usd\","
                + "\"metadata\":{\"orderNo\":\"BO_E1\",\"subscriptionNo\":\"SUB_E1\"}}}}";
        String sigHeader = signStripeWebhook(payload, "whsec_test_enrich_secret");
        com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest whReq =
                new com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest(
                        "stripe", payload.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        "application/json", "UTF-8", Map.of("stripe-signature", sigHeader));

        Invoice enrInv = new Invoice();
        enrInv.setId("in_e1");
        enrInv.setPaymentIntent("pi_e1");
        Subscription enrSub = new Subscription();
        enrSub.setId("sub_e1");
        enrSub.setStatus("active");
        enrSub.setCurrentPeriodStart(1768435200L);
        enrSub.setCurrentPeriodEnd(1771113600L);
        doReturn(enrInv).when(invoiceSvc).retrieve(eq("in_e1"), any(com.stripe.param.InvoiceRetrieveParams.class));
        doReturn(enrSub).when(subSvc).retrieve("sub_e1");
        GatewayWebhookEvent parsed = gw.parseAndVerifyWebhook(whReq);
        assertEquals("pi_e1", parsed.providerTradeNo());
        assertNotNull(parsed.subscriptionData().periodEnd());

        // invoice 补查返回 null 时回退使用 invoiceId 作为 canonical tradeNo；补查抛 StripeException 映射 ServerException
        doReturn(null).when(invoiceSvc).retrieve(eq("in_e1"), any(com.stripe.param.InvoiceRetrieveParams.class));
        assertEquals("in_e1", gw.parseAndVerifyWebhook(whReq).providerTradeNo());

        doThrow(new ApiException("inv fail", "r", "err", 500, null))
                .when(invoiceSvc).retrieve(eq("in_e1"), any(com.stripe.param.InvoiceRetrieveParams.class));
        assertThrows(ServerException.class, () -> gw.parseAndVerifyWebhook(whReq));

        doReturn(enrInv).when(invoiceSvc).retrieve(eq("in_e1"), any(com.stripe.param.InvoiceRetrieveParams.class));
        doThrow(new ApiException("sub fail", "r", "err", 500, null)).when(subSvc).retrieve("sub_e1");
        assertThrows(ServerException.class, () -> gw.parseAndVerifyWebhook(whReq));

        // 3. refundOrder 经 cs_ 会话解析 invoiceId（session=null / invoiceId->pi_ / 无目标 / StripeException）
        doReturn(null).when(sessionSvc).retrieve(eq("cs_null"), any(SessionRetrieveParams.class));
        assertEquals(GatewayRefundState.FAILED_TERMINAL, gw.refundOrder(new GatewayRefundCommand(
                "BO_R1", "cs_null", null, "BR_1", BillingCurrency.USD, 100L, "TEST")).state());

        Session invOnlySess = new Session();
        invOnlySess.setId("cs_inv_id");
        invOnlySess.setInvoice("in_ref_1");
        doReturn(invOnlySess).when(sessionSvc).retrieve(eq("cs_inv_id"), any(SessionRetrieveParams.class));
        Invoice invWithPi = new Invoice();
        invWithPi.setPaymentIntent("pi_from_inv");
        doReturn(invWithPi).when(invoiceSvc).retrieve("in_ref_1");
        Refund refOk = new Refund();
        refOk.setId("re_ok_2");
        refOk.setStatus("succeeded");
        refOk.setAmount(100L);
        doReturn(refOk).when(refundSvc).create(any(RefundCreateParams.class), any(RequestOptions.class));
        assertEquals(GatewayRefundState.SUCCEEDED, gw.refundOrder(new GatewayRefundCommand(
                "BO_R2", "cs_inv_id", null, "BR_2", BillingCurrency.USD, 100L, "TEST")).state());

        Invoice emptyInv = new Invoice();
        doReturn(emptyInv).when(invoiceSvc).retrieve("in_ref_1");
        assertEquals(GatewayRefundState.FAILED_TERMINAL, gw.refundOrder(new GatewayRefundCommand(
                "BO_R3", "cs_inv_id", null, "BR_3", BillingCurrency.USD, 100L, "TEST")).state());

        doThrow(new ApiException("inv err", "r", "err", 500, null)).when(invoiceSvc).retrieve("in_ref_1");
        assertThrows(ServerException.class, () -> gw.refundOrder(new GatewayRefundCommand(
                "BO_R4", "cs_inv_id", null, "BR_4", BillingCurrency.USD, 100L, "TEST")));

        // 4. unbindSubscription：resource_missing (code) 识别为 ALREADY_UNBOUND
        doThrow(new InvalidRequestException("missing", null, null, "resource_missing", 400, null))
                .when(subSvc).cancel(eq("sub_gone"), any(SubscriptionCancelParams.class), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.ALREADY_UNBOUND,
                gw.unbindSubscription(new GatewayUnbindCommand(
                        "SUB_G", "sub_gone", null, BillingRemoteUnbindMode.IMMEDIATE, "k")).state());
    }

    private static String signStripeWebhook(String payload, String secret) throws Exception {
        long ts = java.time.Instant.now().getEpochSecond();
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(
                secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] hash = mac.doFinal((ts + "." + payload).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return "t=" + ts + ",v1=" + sb;
    }

    private static Coupon validCoupon() {
        Coupon c = new Coupon();
        c.setId("verse_auto_renew_12off_once");
        c.setValid(true);
        c.setPercentOff(BigDecimal.valueOf(12));
        c.setDuration("once");
        return c;
    }

    private static Event mockEvent(String id, String type, com.stripe.model.StripeObject obj) {
        Event e = mock(Event.class);
        EventDataObjectDeserializer deser = mock(EventDataObjectDeserializer.class);
        when(e.getId()).thenReturn(id);
        when(e.getType()).thenReturn(type);
        when(e.getCreated()).thenReturn(Instant.now().getEpochSecond());
        when(e.getDataObjectDeserializer()).thenReturn(deser);
        when(deser.getObject()).thenReturn(Optional.of(obj));
        return e;
    }
}
