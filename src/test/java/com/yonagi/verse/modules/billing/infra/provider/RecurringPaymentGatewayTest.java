package com.yonagi.verse.modules.billing.infra.provider;

import com.alipay.api.AlipayClient;
import com.alipay.api.domain.AlipayUserAgreementPageSignModel;
import com.alipay.api.internal.util.AlipaySignature;
import com.alipay.api.request.AlipayTradePayRequest;
import com.alipay.api.request.AlipayUserAgreementPageSignRequest;
import com.alipay.api.request.AlipayUserAgreementQueryRequest;
import com.alipay.api.request.AlipayUserAgreementUnsignRequest;
import com.alipay.api.response.AlipayTradePayResponse;
import com.alipay.api.response.AlipayUserAgreementPageSignResponse;
import com.alipay.api.response.AlipayUserAgreementQueryResponse;
import com.alipay.api.response.AlipayUserAgreementUnsignResponse;
import com.stripe.StripeClient;
import com.stripe.exception.CardException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.RateLimitException;
import com.stripe.model.Coupon;
import com.stripe.model.Customer;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Invoice;
import com.stripe.model.Refund;
import com.stripe.model.Subscription;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.CouponCreateParams;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.InvoicePayParams;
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
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingRemoteUnbindMode;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayAgreementQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayInvoiceQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RecurringPaymentGatewayTest {

    @Test
    void stripeRecurringCheckoutResolvesCustomerCouponCanonicalTradeNoAndRefundViaInvoice() throws Exception {
        BillingProperties props = new BillingProperties();
        props.setEnabled(true);
        props.getAutoRenew().setEnabled(true);
        BillingProperties.Stripe cfg = props.getProviders().getStripe();
        cfg.setEnabled(true);
        cfg.setAutoRenewEnabled(true);
        cfg.setApiKey("sk_test_123");
        cfg.setWebhookSecret("whsec_test_123");

        StripeClient client = mock(StripeClient.class);
        CustomerService customerSvc = mock(CustomerService.class);
        CouponService couponSvc = mock(CouponService.class);
        CheckoutService checkoutSvc = mock(CheckoutService.class);
        SessionService sessionSvc = mock(SessionService.class);
        InvoiceService invoiceSvc = mock(InvoiceService.class);
        SubscriptionService subSvc = mock(SubscriptionService.class);
        RefundService refundSvc = mock(RefundService.class);
        BillingPortalService portalSvc = mock(BillingPortalService.class);
        com.stripe.service.billingportal.SessionService portalSessionSvc =
                mock(com.stripe.service.billingportal.SessionService.class);

        when(client.customers()).thenReturn(customerSvc);
        when(client.coupons()).thenReturn(couponSvc);
        when(client.checkout()).thenReturn(checkoutSvc);
        when(checkoutSvc.sessions()).thenReturn(sessionSvc);
        when(client.invoices()).thenReturn(invoiceSvc);
        when(client.subscriptions()).thenReturn(subSvc);
        when(client.refunds()).thenReturn(refundSvc);
        when(client.billingPortal()).thenReturn(portalSvc);
        when(portalSvc.sessions()).thenReturn(portalSessionSvc);

        StripePaymentGateway gateway = new StripePaymentGateway(props, client);
        assertTrue(gateway.isAutoRenewEnabled());
        assertEquals("CHECKOUT_SUBSCRIPTION", gateway.autoRenewSignMode());
        assertTrue(gateway.supportsCustomerPortal());

        // 1. 首单创建：新建独立 Customer + 404 懒建 12% once Coupon + 创建 subscription Checkout Session
        Customer createdCus = new Customer();
        createdCus.setId("cus_user_1");
        doReturn(createdCus).when(customerSvc).create(any(CustomerCreateParams.class), any(RequestOptions.class));

        doThrow(new InvalidRequestException("not found", null, "req", "resource_missing", 404, null))
                .when(couponSvc).retrieve("verse_auto_renew_12off_once");
        Coupon createdCoupon = new Coupon();
        createdCoupon.setId("verse_auto_renew_12off_once");
        createdCoupon.setValid(true);
        createdCoupon.setPercentOff(BigDecimal.valueOf(12));
        createdCoupon.setDuration("once");
        doReturn(createdCoupon).when(couponSvc).create(any(CouponCreateParams.class), any(RequestOptions.class));

        Session createdSession = new Session();
        createdSession.setId("cs_sub_1");
        createdSession.setUrl("https://checkout.stripe.com/c/pay/cs_sub_1");
        doReturn(createdSession).when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));

        GatewaySubscriptionCheckoutCommand cmd = new GatewaySubscriptionCheckoutCommand(
                "BO_SUB_1", "SUB_1", 100L, 10L, null, "Standard Auto",
                BillingCurrency.USD, 3696L, 4200L, true, LocalDate.of(2026, 1, 15),
                LocalDateTime.of(2026, 1, 15, 11, 0),
                "https://app.example.com/billing/result?orderNo=BO_SUB_1",
                "https://app.example.com/billing/result?orderNo=BO_SUB_1&canceled=1",
                null, "sub-checkout-BO_SUB_1");
        GatewaySubscriptionCheckoutResult res = gateway.createSubscriptionCheckout(cmd);
        assertEquals("cs_sub_1", res.providerSessionId());
        assertEquals("cus_user_1", res.providerCustomerId());

        // 2. queryOrder 展开 Invoice 提取规范 pi_xxx（消除 mode=SUBSCRIPTION payment_intent=null 冲突）
        Session expanded = new Session();
        expanded.setId("cs_sub_1");
        expanded.setMode("subscription");
        expanded.setStatus("complete");
        expanded.setPaymentStatus("paid");
        expanded.setAmountTotal(3696L);
        expanded.setCurrency("usd");
        expanded.setCustomer("cus_user_1");
        expanded.setSubscription("sub_stripe_1");
        Invoice inv = new Invoice();
        inv.setId("in_first_1");
        inv.setPaymentIntent("pi_canonical_1");
        expanded.setInvoiceObject(inv);
        Subscription subObj = new Subscription();
        subObj.setId("sub_stripe_1");
        subObj.setStatus("active");
        subObj.setCurrentPeriodStart(1768435200L);
        subObj.setCurrentPeriodEnd(1771113600L);
        expanded.setSubscriptionObject(subObj);
        doReturn(expanded).when(sessionSvc).retrieve(eq("cs_sub_1"), any(SessionRetrieveParams.class));

        GatewayOrderQueryResult queryResult = gateway.queryOrder("BO_SUB_1", "cs_sub_1", null);
        assertEquals(GatewayPaymentState.PAID, queryResult.state());
        assertEquals("pi_canonical_1", queryResult.providerTradeNo());
        assertEquals("sub_stripe_1", queryResult.providerSubscriptionId());
        assertEquals("in_first_1", queryResult.providerInvoiceId());
        assertNotNull(queryResult.periodEnd());

        // 3. resolveRefundTarget 通过 in_xxx 定位 pi_xxx 退款
        doReturn(inv).when(invoiceSvc).retrieve("in_first_1");
        Refund okRefund = new Refund();
        okRefund.setId("re_1");
        okRefund.setStatus("succeeded");
        okRefund.setAmount(3696L);
        doReturn(okRefund).when(refundSvc).create(any(RefundCreateParams.class), any(RequestOptions.class));
        assertEquals(GatewayRefundState.SUCCEEDED, gateway.refundOrder(new GatewayRefundCommand(
                "BO_SUB_1", "cs_sub_1", "in_first_1", "BR_1", BillingCurrency.USD, 3696L, "CONFLICT")).state());

        // 4. chargeRecurring（PAID / CardException / RateLimitException）与 queryInvoice
        Invoice paidInv = new Invoice();
        paidInv.setId("in_cyc_2");
        paidInv.setStatus("paid");
        paidInv.setPaid(true);
        paidInv.setPaymentIntent("pi_cyc_2");
        paidInv.setAmountPaid(4200L);
        paidInv.setCurrency("usd");
        doReturn(paidInv).when(invoiceSvc).pay(eq("in_cyc_2"), any(InvoicePayParams.class), any(RequestOptions.class));
        GatewayRecurringChargeResult paidCharge = gateway.chargeRecurring(new GatewayRecurringChargeCommand(
                null, "SUB_1", "sub_stripe_1", "in_cyc_2", null, BillingCurrency.USD, 4200L, null, "inv-pay-1"));
        assertEquals(GatewayRecurringChargeResult.ChargeState.PAID, paidCharge.state());
        assertEquals("pi_cyc_2", paidCharge.providerTradeNo());

        doThrow(new CardException("insufficient_funds", "req", "card_declined", null, "insufficient_funds",
                null, 402, null)).when(invoiceSvc).pay(eq("in_cyc_2"), any(InvoicePayParams.class), any(RequestOptions.class));
        assertEquals(GatewayRecurringChargeResult.ChargeState.FAILED_PAYMENT, gateway.chargeRecurring(
                new GatewayRecurringChargeCommand(null, "SUB_1", "sub_stripe_1", "in_cyc_2", null,
                        BillingCurrency.USD, 4200L, null, "inv-pay-2")).state());

        doThrow(new RateLimitException("429", "req", "rate_limit", null, 429, null))
                .when(invoiceSvc).pay(eq("in_cyc_2"), any(InvoicePayParams.class), any(RequestOptions.class));
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNKNOWN_PENDING_QUERY, gateway.chargeRecurring(
                new GatewayRecurringChargeCommand(null, "SUB_1", "sub_stripe_1", "in_cyc_2", null,
                        BillingCurrency.USD, 4200L, null, "inv-pay-3")).state());

        doReturn(paidInv).when(invoiceSvc).retrieve("in_cyc_2");
        assertEquals(GatewayInvoiceQueryResult.InvoiceState.PAID, gateway.queryInvoice("in_cyc_2").state());

        // 5. unbindSubscription：AT_PERIOD_END vs IMMEDIATE(+voidInvoice) vs 404 已取消
        doReturn(subObj).when(subSvc).update(eq("sub_stripe_1"), any(SubscriptionUpdateParams.class), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.CONFIRMED, gateway.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_stripe_1", null, BillingRemoteUnbindMode.AT_PERIOD_END, "k1")).state());

        doReturn(subObj).when(subSvc).cancel(eq("sub_stripe_1"), any(SubscriptionCancelParams.class), any(RequestOptions.class));
        doReturn(paidInv).when(invoiceSvc).voidInvoice(eq("in_open_1"), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.CONFIRMED, gateway.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_stripe_1", "in_open_1", BillingRemoteUnbindMode.IMMEDIATE, "k2")).state());
        verify(invoiceSvc).voidInvoice(eq("in_open_1"), any(RequestOptions.class));

        doThrow(new InvalidRequestException("No such subscription", null, "req", "resource_missing", 404, null))
                .when(subSvc).cancel(eq("sub_gone"), any(SubscriptionCancelParams.class), any(RequestOptions.class));
        assertEquals(GatewayUnbindResult.UnbindState.ALREADY_UNBOUND, gateway.unbindSubscription(
                new GatewayUnbindCommand("SUB_1", "sub_gone", null, BillingRemoteUnbindMode.IMMEDIATE, "k3")).state());

        // 6. Customer Portal URL
        com.stripe.model.billingportal.Session portalSession = new com.stripe.model.billingportal.Session();
        portalSession.setUrl("https://billing.stripe.com/session/live_123");
        doReturn(portalSession).when(portalSessionSvc)
                .create(any(com.stripe.param.billingportal.SessionCreateParams.class));
        assertEquals("https://billing.stripe.com/session/live_123",
                gateway.createCustomerPortalUrl("cus_user_1", "https://app.example.com/tenants"));
    }

    @Test
    void stripeWebhookNormalizationHandlesSubscriptionEventsAndFailsLoudOnEmptyKnownEvent() {
        // 1. 已知事件反序列化为空（API Version 漂移）必须抛 ServerException（HTTP 500），绝不静默 IGNORED
        Event driftedEvent = mock(Event.class);
        EventDataObjectDeserializer emptyDeser = mock(EventDataObjectDeserializer.class);
        when(driftedEvent.getId()).thenReturn("evt_drift_1");
        when(driftedEvent.getType()).thenReturn("invoice.paid");
        when(driftedEvent.getApiVersion()).thenReturn("2025-03-31.basil");
        when(driftedEvent.getDataObjectDeserializer()).thenReturn(emptyDeser);
        when(emptyDeser.getObject()).thenReturn(Optional.empty());
        assertThrows(ServerException.class, () -> StripePaymentGateway.normalizeStripeEvent(driftedEvent));

        // 2. invoice.paid(subscription_cycle) -> SUBSCRIPTION_RENEWAL_PAID
        Invoice cycleInv = new Invoice();
        cycleInv.setId("in_cyc_2");
        cycleInv.setBillingReason("subscription_cycle");
        cycleInv.setSubscription("sub_1");
        cycleInv.setCustomer("cus_1");
        cycleInv.setPaymentIntent("pi_cyc_2");
        cycleInv.setAmountPaid(4200L);
        cycleInv.setCurrency("usd");
        Invoice.SubscriptionDetails subDetails = new Invoice.SubscriptionDetails();
        subDetails.setMetadata(Map.of("subscriptionNo", "SUB_1", "initialOrderNo", "BO_1"));
        cycleInv.setSubscriptionDetails(subDetails);

        Event paidEvent = mock(Event.class);
        EventDataObjectDeserializer paidDeser = mock(EventDataObjectDeserializer.class);
        when(paidEvent.getId()).thenReturn("evt_inv_paid");
        when(paidEvent.getType()).thenReturn("invoice.paid");
        when(paidEvent.getCreated()).thenReturn(Instant.now().getEpochSecond());
        when(paidEvent.getDataObjectDeserializer()).thenReturn(paidDeser);
        when(paidDeser.getObject()).thenReturn(Optional.of(cycleInv));

        GatewayWebhookEvent normalizedPaid = StripePaymentGateway.normalizeStripeEvent(paidEvent);
        assertEquals(GatewayWebhookAction.SUBSCRIPTION_RENEWAL_PAID, normalizedPaid.action());
        assertEquals("pi_cyc_2", normalizedPaid.providerTradeNo());
        assertEquals("SUB_1", normalizedPaid.subscriptionData().subscriptionNo());
        assertEquals("in_cyc_2", normalizedPaid.subscriptionData().providerInvoiceId());

        // 3. invoice.payment_failed(subscription_create) -> IGNORED; subscription_cycle -> SUBSCRIPTION_RENEWAL_FAILED
        Invoice initFailInv = new Invoice();
        initFailInv.setId("in_init_fail");
        initFailInv.setBillingReason("subscription_create");
        Event initFailEvt = mock(Event.class);
        EventDataObjectDeserializer failDeser = mock(EventDataObjectDeserializer.class);
        when(initFailEvt.getId()).thenReturn("evt_init_fail");
        when(initFailEvt.getType()).thenReturn("invoice.payment_failed");
        when(initFailEvt.getDataObjectDeserializer()).thenReturn(failDeser);
        when(failDeser.getObject()).thenReturn(Optional.of(initFailInv));
        assertEquals(GatewayWebhookAction.IGNORED, StripePaymentGateway.normalizeStripeEvent(initFailEvt).action());

        initFailInv.setBillingReason("subscription_cycle");
        assertEquals(GatewayWebhookAction.SUBSCRIPTION_RENEWAL_FAILED,
                StripePaymentGateway.normalizeStripeEvent(initFailEvt).action());

        // 4. customer.subscription.deleted -> SUBSCRIPTION_DELETED
        Subscription sub = new Subscription();
        sub.setId("sub_1");
        sub.setCustomer("cus_1");
        sub.setStatus("canceled");
        sub.setCancelAtPeriodEnd(true);
        sub.setMetadata(Map.of("subscriptionNo", "SUB_1"));
        Event delEvt = mock(Event.class);
        EventDataObjectDeserializer delDeser = mock(EventDataObjectDeserializer.class);
        when(delEvt.getId()).thenReturn("evt_sub_del");
        when(delEvt.getType()).thenReturn("customer.subscription.deleted");
        when(delEvt.getDataObjectDeserializer()).thenReturn(delDeser);
        when(delDeser.getObject()).thenReturn(Optional.of(sub));
        GatewayWebhookEvent delNormalized = StripePaymentGateway.normalizeStripeEvent(delEvt);
        assertEquals(GatewayWebhookAction.SUBSCRIPTION_DELETED, delNormalized.action());
        assertEquals("SUB_1", delNormalized.subscriptionData().subscriptionNo());

        // B-12-1：customer.subscription.updated 携带 status=canceled 必须归一为 SUBSCRIPTION_DELETED
        Event updCanceledEvt = mock(Event.class);
        EventDataObjectDeserializer updCanceledDeser = mock(EventDataObjectDeserializer.class);
        when(updCanceledEvt.getId()).thenReturn("evt_sub_upd_canceled");
        when(updCanceledEvt.getType()).thenReturn("customer.subscription.updated");
        when(updCanceledEvt.getDataObjectDeserializer()).thenReturn(updCanceledDeser);
        when(updCanceledDeser.getObject()).thenReturn(Optional.of(sub));
        assertEquals(GatewayWebhookAction.SUBSCRIPTION_DELETED,
                StripePaymentGateway.normalizeStripeEvent(updCanceledEvt).action());

        // B-12-2：customer.subscription.updated 仅在 previous_attributes.cancel_at_period_end=true -> false 时标记 reverted=true
        Subscription activeSub = new Subscription();
        activeSub.setId("sub_1");
        activeSub.setCustomer("cus_1");
        activeSub.setStatus("active");
        activeSub.setCancelAtPeriodEnd(false);
        activeSub.setMetadata(Map.of("subscriptionNo", "SUB_1"));

        Event.Data dataWithoutPrev = new Event.Data();
        Event outOfOrderEvt = mock(Event.class);
        EventDataObjectDeserializer oooDeser = mock(EventDataObjectDeserializer.class);
        when(outOfOrderEvt.getId()).thenReturn("evt_sub_ooo");
        when(outOfOrderEvt.getType()).thenReturn("customer.subscription.updated");
        when(outOfOrderEvt.getData()).thenReturn(dataWithoutPrev);
        when(outOfOrderEvt.getDataObjectDeserializer()).thenReturn(oooDeser);
        when(oooDeser.getObject()).thenReturn(Optional.of(activeSub));
        GatewayWebhookEvent oooNormalized = StripePaymentGateway.normalizeStripeEvent(outOfOrderEvt);
        assertEquals(GatewayWebhookAction.SUBSCRIPTION_UPDATED, oooNormalized.action());
        assertEquals(Boolean.FALSE, oooNormalized.subscriptionData().cancelAtPeriodEndReverted());

        Event.Data dataWithPrevRevert = new Event.Data();
        dataWithPrevRevert.setPreviousAttributes(Map.of("cancel_at_period_end", Boolean.TRUE));
        Event revertedEvt = mock(Event.class);
        when(revertedEvt.getId()).thenReturn("evt_sub_revert");
        when(revertedEvt.getType()).thenReturn("customer.subscription.updated");
        when(revertedEvt.getData()).thenReturn(dataWithPrevRevert);
        when(revertedEvt.getDataObjectDeserializer()).thenReturn(oooDeser);
        GatewayWebhookEvent revertedNormalized = StripePaymentGateway.normalizeStripeEvent(revertedEvt);
        assertEquals(GatewayWebhookAction.SUBSCRIPTION_UPDATED, revertedNormalized.action());
        assertEquals(Boolean.TRUE, revertedNormalized.subscriptionData().cancelAtPeriodEndReverted());
    }

    @Test
    void alipaySignThenPayRequestWebhookWithoutSellerIdAndChargeClassifications() throws Exception {
        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        KeyPair kp = keyGen.generateKeyPair();
        String privB64 = Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded());
        String pubB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());

        BillingProperties props = new BillingProperties();
        props.setEnabled(true);
        props.getAutoRenew().setEnabled(true);
        BillingProperties.Alipay cfg = props.getProviders().getAlipay();
        cfg.setEnabled(true);
        cfg.setAutoRenewEnabled(true);
        cfg.setGatewayUrl("https://openapi.alipay.com/gateway.do");
        cfg.setAppId("2021000001");
        cfg.setSellerId("2088100000001"); // 交易回调要求校验，协议回调无此字段必须放行
        cfg.setPrivateKey(privB64);
        cfg.setAlipayPublicKey(pubB64);

        AlipayClient mockClient = mock(AlipayClient.class);
        AlipayPaymentGateway gateway = new AlipayPaymentGateway(props, mockClient);
        assertTrue(gateway.isAutoRenewEnabled());
        assertEquals("SIGN_THEN_PAY", gateway.autoRenewSignMode());

        // 1. 验证 AlipayUserAgreementPageSignRequest 严格装配 PeriodRuleParams + QRCODE
        GatewaySubscriptionCheckoutCommand signCmd = new GatewaySubscriptionCheckoutCommand(
                "BO_ALI_1", "SUB_ALI_1", 100L, 10L, null, "标准版自动续费",
                BillingCurrency.CNY, 26312L, 29900L, true, LocalDate.of(2026, 2, 1),
                LocalDateTime.of(2026, 1, 30, 11, 0),
                "https://app.example.com/return", "https://app.example.com/cancel",
                "https://api.example.com/api/v1/billing/webhooks/alipay", "key-1");
        AlipayUserAgreementPageSignRequest signReq =
                AlipayPaymentGateway.buildAgreementPageSignRequest(signCmd, cfg);
        AlipayUserAgreementPageSignModel model = (AlipayUserAgreementPageSignModel) signReq.getBizModel();
        assertEquals("SUB_ALI_1", model.getExternalAgreementNo());
        assertEquals("CYCLE_PAY_AUTH_P", model.getPersonalProductCode());
        assertEquals("CYCLE_PAY_AUTH", model.getProductCode());
        assertEquals("QRCODE", model.getAccessParams().getChannel());
        assertEquals("MONTH", model.getPeriodRuleParams().getPeriodType());
        assertEquals(1L, model.getPeriodRuleParams().getPeriod());
        assertEquals("2026-02-01", model.getPeriodRuleParams().getExecuteTime());
        assertEquals("299.00", model.getPeriodRuleParams().getSingleAmount());

        AlipayUserAgreementPageSignResponse signResp = new AlipayUserAgreementPageSignResponse();
        signResp.setCode("10000");
        signResp.setBody("https://openapi.alipay.com/gateway.do?method=alipay.user.agreement.page.sign");
        when(mockClient.pageExecute(any(AlipayUserAgreementPageSignRequest.class), eq("GET"))).thenReturn(signResp);
        assertEquals("SUB_ALI_1", gateway.createSubscriptionCheckout(signCmd).providerSessionId());

        // 2. dut_user_sign / dut_user_unsign 在配置 seller_id 且回调无 seller_id 时 RSA2 验签必须通过
        Map<String, String> signParams = new LinkedHashMap<>();
        signParams.put("app_id", "2021000001");
        signParams.put("notify_id", "notify_sign_1");
        signParams.put("notify_type", "dut_user_sign");
        signParams.put("external_agreement_no", "SUB_ALI_1");
        signParams.put("agreement_no", "202601300001AGR");
        signParams.put("alipay_user_id", "2088999888");
        signParams.put("status", "NORMAL");
        signParams.put("sign_time", "2026-01-30 10:00:00");
        signParams.put("charset", "UTF-8");
        signParams.put("sign_type", "RSA2");
        GatewayWebhookEvent signEvt = gateway.parseAndVerifyWebhook(signedAlipayWebhook(signParams, privB64));
        assertEquals(GatewayWebhookAction.SUBSCRIPTION_SIGNED, signEvt.action());
        assertEquals("SUB_ALI_1", signEvt.subscriptionData().subscriptionNo());
        assertEquals("202601300001AGR", signEvt.subscriptionData().providerSubscriptionId());

        Map<String, String> unsignParams = new LinkedHashMap<>(signParams);
        unsignParams.put("notify_id", "notify_unsign_1");
        unsignParams.put("notify_type", "dut_user_unsign");
        unsignParams.put("status", "UNSIGN");
        GatewayWebhookEvent unsignEvt = gateway.parseAndVerifyWebhook(signedAlipayWebhook(unsignParams, privB64));
        assertEquals(GatewayWebhookAction.SUBSCRIPTION_DELETED, unsignEvt.action());
        assertEquals("202601300001AGR", unsignEvt.subscriptionData().providerSubscriptionId());

        // 3. queryAgreement / chargeRecurring / unbindSubscription
        AlipayUserAgreementQueryResponse agrOk = new AlipayUserAgreementQueryResponse();
        agrOk.setCode("10000");
        agrOk.setStatus("NORMAL");
        agrOk.setAgreementNo("202601300001AGR");
        when(mockClient.execute(any(AlipayUserAgreementQueryRequest.class))).thenReturn(agrOk);
        assertEquals(GatewayAgreementQueryResult.AgreementState.ACTIVE,
                gateway.queryAgreement("SUB_ALI_1", null).state());

        GatewayRecurringChargeCommand chargeCmd = new GatewayRecurringChargeCommand(
                "BO_CYC_1", "SUB_ALI_1", "202601300001AGR", null, "自动续费",
                BillingCurrency.CNY, 29900L, "https://api.example.com/notify", "cyc-1");
        AlipayTradePayResponse payOk = new AlipayTradePayResponse();
        payOk.setCode("10000");
        payOk.setTradeNo("20260301001");
        payOk.setTotalAmount("299.00");
        payOk.setGmtPayment(new Date());
        when(mockClient.execute(any(AlipayTradePayRequest.class))).thenReturn(payOk);
        assertEquals(GatewayRecurringChargeResult.ChargeState.PAID, gateway.chargeRecurring(chargeCmd).state());

        AlipayTradePayResponse payLimit = new AlipayTradePayResponse();
        payLimit.setCode("40004");
        payLimit.setSubCode("ACQ.BEYOND_PAY_RESTRICTION");
        payLimit.setSubMsg("超过单笔限额");
        when(mockClient.execute(any(AlipayTradePayRequest.class))).thenReturn(payLimit);
        assertEquals(GatewayRecurringChargeResult.ChargeState.FAILED_PAYMENT, gateway.chargeRecurring(chargeCmd).state());

        AlipayTradePayResponse payUnbound = new AlipayTradePayResponse();
        payUnbound.setCode("40004");
        payUnbound.setSubCode("ACQ.USER_NOT_SIGN");
        when(mockClient.execute(any(AlipayTradePayRequest.class))).thenReturn(payUnbound);
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNBOUND_ON_PROVIDER, gateway.chargeRecurring(chargeCmd).state());

        AlipayTradePayResponse payWait = new AlipayTradePayResponse();
        payWait.setCode("10003");
        when(mockClient.execute(any(AlipayTradePayRequest.class))).thenReturn(payWait);
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNKNOWN_PENDING_QUERY, gateway.chargeRecurring(chargeCmd).state());

        // B-07：ACQ.TRADE_HAS_SUCCESS / ACQ.TRADE_HAS_CLOSE 必须按 UNKNOWN_PENDING_QUERY 查单收敛，禁止误判 FAILED_PAYMENT 关单
        AlipayTradePayResponse payAlreadySuccess = new AlipayTradePayResponse();
        payAlreadySuccess.setCode("40004");
        payAlreadySuccess.setSubCode("ACQ.TRADE_HAS_SUCCESS");
        when(mockClient.execute(any(AlipayTradePayRequest.class))).thenReturn(payAlreadySuccess);
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNKNOWN_PENDING_QUERY,
                gateway.chargeRecurring(chargeCmd).state());

        AlipayTradePayResponse payAlreadyClose = new AlipayTradePayResponse();
        payAlreadyClose.setCode("40004");
        payAlreadyClose.setSubCode("ACQ.TRADE_HAS_CLOSE");
        when(mockClient.execute(any(AlipayTradePayRequest.class))).thenReturn(payAlreadyClose);
        assertEquals(GatewayRecurringChargeResult.ChargeState.UNKNOWN_PENDING_QUERY,
                gateway.chargeRecurring(chargeCmd).state());

        // B-08：网关级失败 code="20000" 且 subCode=null 时 AlipayResponse.isSuccess() 为 true，必须按 code=="10000" 拦截绝不误判成功
        com.alipay.api.response.AlipayTradeQueryResponse gateway20000Query =
                new com.alipay.api.response.AlipayTradeQueryResponse();
        gateway20000Query.setCode("20000");
        gateway20000Query.setMsg("Service Currently Unavailable");
        when(mockClient.execute(any(com.alipay.api.request.AlipayTradeQueryRequest.class)))
                .thenReturn(gateway20000Query);
        assertThrows(ServerException.class, () -> gateway.queryOrder("BO_CYC_1", "BO_CYC_1", null));

        com.alipay.api.response.AlipayTradeCloseResponse gateway20000Close =
                new com.alipay.api.response.AlipayTradeCloseResponse();
        gateway20000Close.setCode("20000");
        when(mockClient.execute(any(com.alipay.api.request.AlipayTradeCloseRequest.class)))
                .thenReturn(gateway20000Close);
        assertEquals(com.yonagi.verse.modules.billing.domain.gateway.GatewayCloseOutcome.FAILED,
                gateway.closeOrder("BO_CYC_1", "BO_CYC_1"));

        com.alipay.api.response.AlipayTradeRefundResponse gateway20000Refund =
                new com.alipay.api.response.AlipayTradeRefundResponse();
        gateway20000Refund.setCode("20000");
        assertEquals(AlipayPaymentGateway.AlipayRefundAction.THROW_RETRYABLE,
                AlipayPaymentGateway.classifyRefundResponse(gateway20000Refund, 29900L).action());

        com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse gateway20000RefundQuery =
                new com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse();
        gateway20000RefundQuery.setCode("20000");
        assertThrows(ServerException.class,
                () -> AlipayPaymentGateway.parseRefundQueryResponse(gateway20000RefundQuery, 29900L));

        // I-13：refundOrder 遇 fund_change=N 且反查发现 FAILED_TERMINAL（如金额不符）必须直接透传 FAILED_TERMINAL 而非掩盖为 PROCESSING
        com.alipay.api.response.AlipayTradeRefundResponse fundChangeN =
                new com.alipay.api.response.AlipayTradeRefundResponse();
        fundChangeN.setCode("10000");
        fundChangeN.setFundChange("N");
        when(mockClient.execute(any(com.alipay.api.request.AlipayTradeRefundRequest.class))).thenReturn(fundChangeN);
        com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse mismatchedRefundQuery =
                new com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse();
        mismatchedRefundQuery.setCode("10000");
        mismatchedRefundQuery.setRefundStatus("REFUND_SUCCESS");
        mismatchedRefundQuery.setRefundAmount("1.00");
        when(mockClient.execute(any(com.alipay.api.request.AlipayTradeFastpayRefundQueryRequest.class)))
                .thenReturn(mismatchedRefundQuery);
        assertEquals(GatewayRefundState.FAILED_TERMINAL, gateway.refundOrder(new GatewayRefundCommand(
                "BO_CYC_1", "BO_CYC_1", "20260301001", "BR_MISMATCH", BillingCurrency.CNY, 29900L, "TEST")).state());

        AlipayUserAgreementUnsignResponse unsignOk = new AlipayUserAgreementUnsignResponse();
        unsignOk.setCode("10000");
        when(mockClient.execute(any(AlipayUserAgreementUnsignRequest.class))).thenReturn(unsignOk);
        assertEquals(GatewayUnbindResult.UnbindState.CONFIRMED, gateway.unbindSubscription(
                new GatewayUnbindCommand("SUB_ALI_1", "202601300001AGR", null,
                        BillingRemoteUnbindMode.IMMEDIATE, "u1")).state());
    }

    private static GatewayWebhookRequest signedAlipayWebhook(Map<String, String> params, String privKey) throws Exception {
        Map<String, String> toSign = new LinkedHashMap<>(params);
        toSign.remove("sign");
        toSign.remove("sign_type");
        String signContent = AlipaySignature.getSignCheckContentV1(toSign);
        String signature = AlipaySignature.rsa256Sign(signContent, privKey, "UTF-8");
        Map<String, String> full = new LinkedHashMap<>(params);
        full.put("sign", signature);
        String body = full.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        return new GatewayWebhookRequest("alipay", body.getBytes(StandardCharsets.UTF_8),
                "application/x-www-form-urlencoded", "UTF-8", Map.of());
    }
}
