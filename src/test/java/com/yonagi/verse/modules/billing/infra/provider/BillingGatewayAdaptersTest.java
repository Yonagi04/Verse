package com.yonagi.verse.modules.billing.infra.provider;

import com.alipay.api.AlipayApiException;
import com.alipay.api.AlipayClient;
import com.alipay.api.internal.util.AlipaySignature;
import com.alipay.api.request.AlipayTradeCloseRequest;
import com.alipay.api.request.AlipayTradeFastpayRefundQueryRequest;
import com.alipay.api.request.AlipayTradePagePayRequest;
import com.alipay.api.request.AlipayTradeQueryRequest;
import com.alipay.api.request.AlipayTradeRefundRequest;
import com.alipay.api.response.AlipayTradeCloseResponse;
import com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse;
import com.alipay.api.response.AlipayTradePagePayResponse;
import com.alipay.api.response.AlipayTradeQueryResponse;
import com.alipay.api.response.AlipayTradeRefundResponse;
import com.stripe.StripeClient;
import com.stripe.exception.ApiException;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.CardException;
import com.stripe.exception.IdempotencyException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.RateLimitException;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Refund;
import com.stripe.model.StripeCollection;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.RefundListParams;
import com.stripe.param.checkout.SessionCreateParams;
import com.stripe.param.checkout.SessionRetrieveParams;
import com.stripe.service.CheckoutService;
import com.stripe.service.RefundService;
import com.stripe.service.checkout.SessionService;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCloseOutcome;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundQueryCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.domain.gateway.WebhookVerificationException;
import com.yonagi.verse.modules.billing.infra.adapter.BillingCheckoutCapabilityAdapter;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BillingGatewayAdaptersTest {

    @Test
    void alipayGatewaySeparatesCheckoutAndSettlementAndRejectsSocksProxy() {
        BillingProperties props = new BillingProperties();
        props.setEnabled(false);
        BillingProperties.Alipay cfg = props.getProviders().getAlipay();
        cfg.setEnabled(true);
        cfg.setGatewayUrl("https://openapi-sandbox.dl.alipaydev.com/gateway.do");
        cfg.setAppId("2021000001");
        cfg.setPrivateKey("priv-key");
        cfg.setAlipayPublicKey("pub-key");

        AlipayPaymentGateway gateway = new AlipayPaymentGateway(props);
        // 总开关关闭时停新单但结算凭据仍就绪
        assertFalse(gateway.isCheckoutEnabled());
        assertTrue(gateway.isSettlementConfigured());
        assertEquals("success", gateway.ackSuccess().body());
        assertEquals("failure", gateway.ackFailure(400, "INVALID").body());
        assertEquals(GatewayWebhookAction.PAID, AlipayPaymentGateway.mapTradeStatusToAction("TRADE_SUCCESS"));
        assertEquals(GatewayWebhookAction.CLOSED, AlipayPaymentGateway.mapTradeStatusToAction("TRADE_CLOSED"));
        assertEquals(GatewayWebhookAction.IGNORED, AlipayPaymentGateway.mapTradeStatusToAction("WAIT_BUYER_PAY"));

        GatewayWebhookRequest missingSig = new GatewayWebhookRequest(
                "alipay", "out_trade_no=BO1".getBytes(StandardCharsets.UTF_8),
                "application/x-www-form-urlencoded", "UTF-8", Map.of());
        assertThrows(WebhookVerificationException.class, () -> gateway.parseAndVerifyWebhook(missingSig));

        // 支付宝配置 SOCKS5 代理快速失败
        cfg.setProxyUrl("socks5://127.0.0.1:7890");
        assertThrows(IllegalArgumentException.class, () -> new AlipayPaymentGateway(props));
    }

    @Test
    void stripeGatewayEnforcesExpiryFloorAndNormalizesSessionEvents() {
        Instant now = Instant.parse("2026-12-19T02:00:00Z");
        LocalDateTime local30Min = LocalDateTime.ofInstant(now.plusSeconds(1800L), ZoneId.of("Asia/Shanghai"));
        long stripeExpiry = StripePaymentGateway.computeStripeExpiresAtEpochSeconds(local30Min, now);
        assertTrue(stripeExpiry >= now.getEpochSecond() + 33L * 60L);

        assertEquals(GatewayWebhookAction.PAID,
                StripePaymentGateway.mapStripeEventToAction("checkout.session.completed", "paid"));
        assertEquals(GatewayWebhookAction.IGNORED,
                StripePaymentGateway.mapStripeEventToAction("checkout.session.completed", "unpaid"));
        assertEquals(GatewayWebhookAction.IGNORED,
                StripePaymentGateway.mapStripeEventToAction("payment_intent.payment_failed", "unpaid"));
        assertEquals(GatewayWebhookAction.CLOSED,
                StripePaymentGateway.mapStripeEventToAction("checkout.session.expired", "unpaid"));

        Event mockEvent = mock(Event.class);
        EventDataObjectDeserializer deser = mock(EventDataObjectDeserializer.class);
        Session session = new Session();
        session.setId("cs_test_1");
        session.setClientReferenceId("BO_STRIPE_1");
        session.setMetadata(Map.of("orderNo", "BO_STRIPE_1"));
        session.setPaymentIntent("pi_1");
        session.setPaymentStatus("paid");
        session.setAmountTotal(4200L);
        session.setCurrency("usd");
        session.setStatus("complete");
        when(mockEvent.getId()).thenReturn("evt_1");
        when(mockEvent.getType()).thenReturn("checkout.session.completed");
        when(mockEvent.getCreated()).thenReturn(now.getEpochSecond());
        when(mockEvent.getDataObjectDeserializer()).thenReturn(deser);
        when(deser.getObject()).thenReturn(Optional.of(session));

        GatewayWebhookEvent normalized = StripePaymentGateway.normalizeStripeEvent(mockEvent);
        assertEquals(GatewayWebhookAction.PAID, normalized.action());
        assertEquals("BO_STRIPE_1", normalized.orderNo());
        assertEquals("pi_1", normalized.providerTradeNo());
        assertEquals(4200L, normalized.paidAmountMinor());
        assertEquals("USD", normalized.currency());

        GatewayOrderQueryResult query = StripePaymentGateway.toQueryResult(session);
        assertEquals(GatewayPaymentState.PAID, query.state());
        assertEquals("pi_1", query.providerTradeNo());

        // metadata.orderNo 与 client_reference_id 不一致直接拒收
        session.setMetadata(Map.of("orderNo", "BO_OTHER"));
        assertThrows(WebhookVerificationException.class, () -> StripePaymentGateway.normalizeStripeEvent(mockEvent));
    }

    @Test
    void capabilityAdapterValidatesReturnAndNotifyBaseUrlsOnlyWhenEnabled() {
        BillingProperties props = new BillingProperties();
        props.setEnabled(true);
        props.getProviders().getStripe().setEnabled(true);
        props.getProviders().getStripe().setApiKey("sk_key");
        props.getProviders().getStripe().setWebhookSecret("whsec_key");
        props.setReturnBaseUrl("");

        StripePaymentGateway stripe = new StripePaymentGateway(props);
        BillingCheckoutCapabilityAdapter adapter = new BillingCheckoutCapabilityAdapter(props, List.of(stripe));
        assertTrue(adapter.isPaymentCheckoutEnabled());
        // 缺少 return-base-url 启动校验失败
        assertThrows(IllegalArgumentException.class, adapter::afterPropertiesSet);

        // 仅启用 Stripe 时无需 notify-base-url，填写合法 return-base-url 即可通过
        props.setReturnBaseUrl("https://app.example.com");
        adapter.afterPropertiesSet();

        // 启用支付宝时必须配置合法 notify-base-url
        BillingProperties alipayProps = new BillingProperties();
        alipayProps.setEnabled(true);
        alipayProps.setReturnBaseUrl("https://app.example.com");
        alipayProps.setNotifyBaseUrl("");
        BillingProperties.Alipay alipayCfg = alipayProps.getProviders().getAlipay();
        alipayCfg.setEnabled(true);
        alipayCfg.setGatewayUrl("https://openapi-sandbox.dl.alipaydev.com/gateway.do");
        alipayCfg.setAppId("2021000001");
        alipayCfg.setPrivateKey("priv-key");
        alipayCfg.setAlipayPublicKey("pub-key");
        AlipayPaymentGateway alipay = new AlipayPaymentGateway(alipayProps);
        BillingCheckoutCapabilityAdapter alipayAdapter =
                new BillingCheckoutCapabilityAdapter(alipayProps, List.of(alipay));
        assertThrows(IllegalArgumentException.class, alipayAdapter::afterPropertiesSet);

        alipayProps.setNotifyBaseUrl("https://api.example.com/");
        alipayAdapter.afterPropertiesSet();
        assertTrue(alipayAdapter.isPaymentCheckoutEnabled());

        // 总开关关闭时对外不暴露收银能力
        alipayProps.setEnabled(false);
        assertFalse(alipayAdapter.isPaymentCheckoutEnabled());

        // FormUrlEncodedDecoder 边界解析（空串、无等号键值对、重复键覆盖）
        assertTrue(FormUrlEncodedDecoder.decode(new byte[0], null).isEmpty());
        Map<String, String> decoded = FormUrlEncodedDecoder.decode(
                "a=1&empty=&flag&b=hello+world".getBytes(StandardCharsets.UTF_8), "UTF-8");
        assertEquals("1", decoded.get("a"));
        assertEquals("", decoded.get("empty"));
        assertEquals("", decoded.get("flag"));
        assertEquals("hello world", decoded.get("b"));
    }

    @Test
    void alipayAndStripeRefundParsersEnforceProtocolRulesAndExceptionOrder() {
        // 1. 支付宝 refund 响应分类：fund_change=Y 金额一致成功、金额不符终态、fund_change=N 查单、subCode 三分流
        AlipayTradeRefundResponse ok = new AlipayTradeRefundResponse();
        ok.setCode("10000");
        ok.setFundChange("Y");
        ok.setRefundFee("299.00");
        AlipayPaymentGateway.AlipayRefundClassification okClass =
                AlipayPaymentGateway.classifyRefundResponse(ok, 29900L);
        assertEquals(AlipayPaymentGateway.AlipayRefundAction.RETURN_RESULT, okClass.action());
        assertEquals(GatewayRefundState.SUCCEEDED, okClass.result().state());

        ok.setRefundFee("100.00");
        assertEquals(GatewayRefundState.FAILED_TERMINAL,
                AlipayPaymentGateway.classifyRefundResponse(ok, 29900L).result().state());

        ok.setFundChange("N");
        assertEquals(AlipayPaymentGateway.AlipayRefundAction.VERIFY_FUND_CHANGE_N,
                AlipayPaymentGateway.classifyRefundResponse(ok, 29900L).action());

        AlipayTradeRefundResponse sysErr = new AlipayTradeRefundResponse();
        sysErr.setCode("40004");
        sysErr.setSubCode("ACQ.SYSTEM_ERROR");
        assertEquals(AlipayPaymentGateway.AlipayRefundAction.THROW_RETRYABLE,
                AlipayPaymentGateway.classifyRefundResponse(sysErr, 29900L).action());

        sysErr.setSubCode("ACQ.TRADE_HAS_CLOSE");
        assertEquals(AlipayPaymentGateway.AlipayRefundAction.VERIFY_THEN_TERMINAL,
                AlipayPaymentGateway.classifyRefundResponse(sysErr, 29900L).action());

        sysErr.setSubCode("ACQ.SELLER_BALANCE_NOT_ENOUGH");
        assertEquals(GatewayRefundState.FAILED_TERMINAL,
                AlipayPaymentGateway.classifyRefundResponse(sysErr, 29900L).result().state());

        // 2. 支付宝 fastpay.refund.query 解析：仅 REFUND_SUCCESS 且金额匹配判 SUCCEEDED
        AlipayTradeFastpayRefundQueryResponse qResp = new AlipayTradeFastpayRefundQueryResponse();
        qResp.setCode("10000");
        qResp.setRefundStatus("REFUND_SUCCESS");
        qResp.setRefundAmount("299.00");
        assertEquals(GatewayRefundState.SUCCEEDED,
                AlipayPaymentGateway.parseRefundQueryResponse(qResp, 29900L).state());

        qResp.setRefundAmount("1.00");
        assertEquals(GatewayRefundState.FAILED_TERMINAL,
                AlipayPaymentGateway.parseRefundQueryResponse(qResp, 29900L).state());

        AlipayTradeFastpayRefundQueryResponse qEmpty = new AlipayTradeFastpayRefundQueryResponse();
        qEmpty.setCode("10000");
        assertEquals(GatewayRefundState.NOT_FOUND,
                AlipayPaymentGateway.parseRefundQueryResponse(qEmpty, 29900L).state());

        AlipayTradeFastpayRefundQueryResponse qErr = new AlipayTradeFastpayRefundQueryResponse();
        qErr.setCode("40004");
        qErr.setSubCode("ACQ.TRADE_NOT_EXIST");
        assertEquals(GatewayRefundState.FAILED_TERMINAL,
                AlipayPaymentGateway.parseRefundQueryResponse(qErr, 29900L).state());
        qErr.setSubCode("ACQ.SYSTEM_ERROR");
        assertThrows(ServerException.class, () -> AlipayPaymentGateway.parseRefundQueryResponse(qErr, 29900L));

        // 3. Stripe 退款状态映射与异常顺序（RateLimitException 继承 InvalidRequestException，必须先按可重试抛出）
        Refund r = new Refund();
        r.setId("re_1");
        r.setStatus("succeeded");
        r.setAmount(4200L);
        GatewayRefundResult stripeOk = StripePaymentGateway.mapStripeRefund(r, 4200L);
        assertEquals(GatewayRefundState.SUCCEEDED, stripeOk.state());
        assertEquals("re_1", stripeOk.providerRefundNo());

        r.setAmount(100L);
        assertEquals(GatewayRefundState.FAILED_TERMINAL, StripePaymentGateway.mapStripeRefund(r, 4200L).state());

        r.setStatus("pending");
        assertEquals(GatewayRefundState.PROCESSING, StripePaymentGateway.mapStripeRefund(r, 4200L).state());

        RateLimitException rateEx = new RateLimitException("429", "req", "rate_limit", null, 429, null);
        assertThrows(ServerException.class, () -> StripePaymentGateway.classifyStripeRefundException(rateEx));
        InvalidRequestException invEx = new InvalidRequestException("bad", null, "req", "invalid", 400, null);
        assertEquals(GatewayRefundState.FAILED_TERMINAL,
                StripePaymentGateway.classifyStripeRefundException(invEx).state());
        IdempotencyException idemEx = new IdempotencyException("idem", "req", "idempotency_error", 400);
        assertEquals(GatewayRefundState.FAILED_TERMINAL,
                StripePaymentGateway.classifyStripeRefundException(idemEx).state());
        ApiException apiEx = new ApiException("502", "req", "api_err", 502, null);
        assertThrows(ServerException.class, () -> StripePaymentGateway.classifyStripeRefundException(apiEx));
        assertEquals(GatewayRefundState.NOT_FOUND, StripePaymentGateway.mapStripeRefund(null, 4200L).state());
        r.setStatus("failed");
        r.setFailureReason("expired_or_canceled_card");
        assertEquals(GatewayRefundState.FAILED_TERMINAL, StripePaymentGateway.mapStripeRefund(r, 4200L).state());
    }

    @Test
    void alipayGatewayCoversRsa2WebhookVerificationAndMockedClientOperations() throws Exception {
        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        KeyPair kp = keyGen.generateKeyPair();
        String privB64 = Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded());
        String pubB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());

        BillingProperties unconfiguredProps = new BillingProperties();
        AlipayPaymentGateway unconfigured = new AlipayPaymentGateway(unconfiguredProps);
        assertThrows(WebhookVerificationException.class, () -> unconfigured.parseAndVerifyWebhook(
                new GatewayWebhookRequest("alipay", new byte[0], "application/x-www-form-urlencoded", "UTF-8", Map.of())));

        BillingProperties props = new BillingProperties();
        props.setEnabled(true);
        BillingProperties.Alipay cfg = props.getProviders().getAlipay();
        cfg.setEnabled(true);
        cfg.setGatewayUrl("https://openapi-sandbox.dl.alipaydev.com/gateway.do");
        cfg.setAppId("2021000001");
        cfg.setSellerId("2088100000001");
        cfg.setPrivateKey(privB64);
        cfg.setAlipayPublicKey(pubB64);
        cfg.setProxyUrl("http://127.0.0.1:8888");
        AlipayPaymentGateway gateway = new AlipayPaymentGateway(props);
        assertEquals(BillingCurrency.CNY, gateway.currency());
        assertEquals(CheckoutType.REDIRECT_URL, gateway.checkoutType());
        assertTrue(gateway.isCheckoutEnabled());
        assertTrue(gateway.supportsRemoteClose());
        assertFalse(gateway.guaranteesPreAuthRemoteClose());
        assertEquals("http", gateway.validateProxyIfPresent().getScheme());

        // 1. RSA2 Webhook 验签：有效成功、关闭、伪造签名、appId/sellerId/notifyId/金额异常
        Map<String, String> paidParams = new LinkedHashMap<>();
        paidParams.put("app_id", "2021000001");
        paidParams.put("seller_id", "2088100000001");
        paidParams.put("notify_id", "notify_ok_1");
        paidParams.put("trade_status", "TRADE_SUCCESS");
        paidParams.put("out_trade_no", "BO_ALI_1");
        paidParams.put("trade_no", "202612190001");
        paidParams.put("total_amount", "299.00");
        paidParams.put("gmt_payment", "2026-12-19 10:00:00");
        paidParams.put("charset", "UTF-8");
        paidParams.put("sign_type", "RSA2");
        GatewayWebhookEvent paidEvent = gateway.parseAndVerifyWebhook(signedAlipayWebhook(paidParams, privB64));
        assertEquals(GatewayWebhookAction.PAID, paidEvent.action());
        assertEquals(29900L, paidEvent.paidAmountMinor());
        assertEquals("CNY", paidEvent.currency());
        assertEquals("BO_ALI_1", paidEvent.orderNo());
        assertNotNull(paidEvent.paidAt());

        Map<String, String> closedParams = new LinkedHashMap<>(paidParams);
        closedParams.put("trade_status", "TRADE_CLOSED");
        closedParams.put("gmt_payment", "not-a-time");
        GatewayWebhookEvent closedEvent = gateway.parseAndVerifyWebhook(signedAlipayWebhook(closedParams, privB64));
        assertEquals(GatewayWebhookAction.CLOSED, closedEvent.action());
        assertNull(closedEvent.paidAt());

        Map<String, String> badSigParams = new LinkedHashMap<>(paidParams);
        badSigParams.put("sign", "invalid-base64-sig");
        assertThrows(WebhookVerificationException.class, () -> gateway.parseAndVerifyWebhook(
                new GatewayWebhookRequest("alipay", encodeForm(badSigParams),
                        "application/x-www-form-urlencoded", "UTF-8", Map.of())));

        Map<String, String> wrongApp = new LinkedHashMap<>(paidParams);
        wrongApp.put("app_id", "9999999");
        assertEquals("APP_ID_MISMATCH", assertThrows(WebhookVerificationException.class,
                () -> gateway.parseAndVerifyWebhook(signedAlipayWebhook(wrongApp, privB64))).reasonCode());

        Map<String, String> wrongSeller = new LinkedHashMap<>(paidParams);
        wrongSeller.put("seller_id", "2088999");
        assertEquals("SELLER_ID_MISMATCH", assertThrows(WebhookVerificationException.class,
                () -> gateway.parseAndVerifyWebhook(signedAlipayWebhook(wrongSeller, privB64))).reasonCode());

        Map<String, String> noNotifyId = new LinkedHashMap<>(paidParams);
        noNotifyId.remove("notify_id");
        assertEquals("MISSING_NOTIFY_ID", assertThrows(WebhookVerificationException.class,
                () -> gateway.parseAndVerifyWebhook(signedAlipayWebhook(noNotifyId, privB64))).reasonCode());

        Map<String, String> badAmount = new LinkedHashMap<>(paidParams);
        badAmount.put("total_amount", "abc");
        assertEquals("INVALID_AMOUNT", assertThrows(WebhookVerificationException.class,
                () -> gateway.parseAndVerifyWebhook(signedAlipayWebhook(badAmount, privB64))).reasonCode());

        // 2. Mock AlipayClient：createCheckout / queryOrder / closeOrder / refundOrder / queryRefund
        AlipayClient mockClient = mock(AlipayClient.class);
        ReflectionTestUtils.setField(gateway, "cachedClient", mockClient);

        GatewayCheckoutCommand checkoutCmd = new GatewayCheckoutCommand(
                "BO_ALI_1", 100L, "标准版月付", BillingCurrency.CNY, 29900L,
                LocalDateTime.of(2026, 12, 19, 12, 0),
                "https://app.example.com/return", "https://app.example.com/cancel",
                "https://api.example.com/notify", "req-1");
        AlipayTradePagePayResponse pageOk = new AlipayTradePagePayResponse();
        pageOk.setCode("10000");
        pageOk.setBody("https://openapi-sandbox.dl.alipaydev.com/gateway.do?sign=abc");
        when(mockClient.pageExecute(any(AlipayTradePagePayRequest.class), eq("GET"))).thenReturn(pageOk);
        GatewayCheckoutResult checkoutRes = gateway.createCheckout(checkoutCmd);
        assertEquals(CheckoutType.REDIRECT_URL, checkoutRes.checkoutType());
        assertTrue(checkoutRes.checkoutPayload().contains("alipaydev.com"));

        AlipayTradePagePayResponse pageFail = new AlipayTradePagePayResponse();
        pageFail.setCode("40004");
        pageFail.setSubCode("ACQ.INVALID_PARAMETER");
        when(mockClient.pageExecute(any(AlipayTradePagePayRequest.class), eq("GET"))).thenReturn(pageFail);
        assertThrows(ClientException.class, () -> gateway.createCheckout(checkoutCmd));
        when(mockClient.pageExecute(any(AlipayTradePagePayRequest.class), eq("GET")))
                .thenThrow(new AlipayApiException("sign error"));
        assertThrows(ClientException.class, () -> gateway.createCheckout(checkoutCmd));

        // queryOrder: PAID / CLOSED / PENDING / NOT_FOUND / 失败 / null / 异常
        AlipayTradeQueryResponse qPaid = new AlipayTradeQueryResponse();
        qPaid.setCode("10000");
        qPaid.setTradeStatus("TRADE_SUCCESS");
        qPaid.setTradeNo("T_1");
        qPaid.setTotalAmount("299.00");
        qPaid.setSendPayDate(new Date());
        when(mockClient.execute(any(AlipayTradeQueryRequest.class))).thenReturn(qPaid);
        GatewayOrderQueryResult qrPaid = gateway.queryOrder("BO_ALI_1", "BO_ALI_1", "T_1");
        assertEquals(GatewayPaymentState.PAID, qrPaid.state());
        assertEquals(29900L, qrPaid.paidAmountMinor());

        AlipayTradeQueryResponse qClosed = new AlipayTradeQueryResponse();
        qClosed.setCode("10000");
        qClosed.setTradeStatus("TRADE_CLOSED");
        when(mockClient.execute(any(AlipayTradeQueryRequest.class))).thenReturn(qClosed);
        assertEquals(GatewayPaymentState.CLOSED, gateway.queryOrder("BO_ALI_1", "BO_ALI_1", null).state());

        AlipayTradeQueryResponse qWait = new AlipayTradeQueryResponse();
        qWait.setCode("10000");
        qWait.setTradeStatus("WAIT_BUYER_PAY");
        when(mockClient.execute(any(AlipayTradeQueryRequest.class))).thenReturn(qWait);
        assertEquals(GatewayPaymentState.PENDING, gateway.queryOrder("BO_ALI_1", "BO_ALI_1", null).state());

        AlipayTradeQueryResponse qNotFound = new AlipayTradeQueryResponse();
        qNotFound.setCode("40004");
        qNotFound.setSubCode("ACQ.TRADE_NOT_EXIST");
        when(mockClient.execute(any(AlipayTradeQueryRequest.class))).thenReturn(qNotFound);
        assertEquals(GatewayPaymentState.NOT_FOUND, gateway.queryOrder("BO_ALI_1", "BO_ALI_1", null).state());

        AlipayTradeQueryResponse qErr = new AlipayTradeQueryResponse();
        qErr.setCode("40004");
        qErr.setSubCode("ACQ.SYSTEM_ERROR");
        when(mockClient.execute(any(AlipayTradeQueryRequest.class))).thenReturn(qErr);
        assertThrows(ServerException.class, () -> gateway.queryOrder("BO_ALI_1", "BO_ALI_1", null));
        when(mockClient.execute(any(AlipayTradeQueryRequest.class))).thenReturn(null);
        assertThrows(ServerException.class, () -> gateway.queryOrder("BO_ALI_1", "BO_ALI_1", null));
        when(mockClient.execute(any(AlipayTradeQueryRequest.class))).thenThrow(new AlipayApiException("net"));
        assertThrows(ServerException.class, () -> gateway.queryOrder("BO_ALI_1", "BO_ALI_1", null));

        // closeOrder: 成功 / 未建单 / 拒绝 / null / 异常
        AlipayTradeCloseResponse closeOk = new AlipayTradeCloseResponse();
        closeOk.setCode("10000");
        when(mockClient.execute(any(AlipayTradeCloseRequest.class))).thenReturn(closeOk);
        assertEquals(GatewayCloseOutcome.CLOSED_CONFIRMED, gateway.closeOrder("BO_ALI_1", "BO_ALI_1"));
        AlipayTradeCloseResponse closeNotFound = new AlipayTradeCloseResponse();
        closeNotFound.setCode("40004");
        closeNotFound.setSubCode("ACQ.TRADE_NOT_EXIST");
        when(mockClient.execute(any(AlipayTradeCloseRequest.class))).thenReturn(closeNotFound);
        assertEquals(GatewayCloseOutcome.NOT_FOUND_ON_PROVIDER, gateway.closeOrder("BO_ALI_1", "BO_ALI_1"));
        AlipayTradeCloseResponse closeReject = new AlipayTradeCloseResponse();
        closeReject.setCode("40004");
        closeReject.setSubCode("ACQ.REASON_TRADE_STATUS_INVALID");
        when(mockClient.execute(any(AlipayTradeCloseRequest.class))).thenReturn(closeReject);
        assertEquals(GatewayCloseOutcome.FAILED, gateway.closeOrder("BO_ALI_1", "BO_ALI_1"));
        when(mockClient.execute(any(AlipayTradeCloseRequest.class))).thenReturn(null);
        assertEquals(GatewayCloseOutcome.FAILED, gateway.closeOrder("BO_ALI_1", "BO_ALI_1"));
        when(mockClient.execute(any(AlipayTradeCloseRequest.class))).thenThrow(new AlipayApiException("io"));
        assertEquals(GatewayCloseOutcome.FAILED, gateway.closeOrder("BO_ALI_1", "BO_ALI_1"));

        // refundOrder & queryRefund 全分支
        GatewayRefundCommand refundCmd = new GatewayRefundCommand(
                "BO_ALI_1", "BO_ALI_1", "T_1", "BR_1", BillingCurrency.CNY, 29900L, "LATE_PAID");
        AlipayTradeRefundResponse refOk = new AlipayTradeRefundResponse();
        refOk.setCode("10000");
        refOk.setFundChange("Y");
        refOk.setRefundFee("299.00");
        refOk.setRefundSettlementId("SET_1");
        refOk.setGmtRefundPay(new Date());
        when(mockClient.execute(any(AlipayTradeRefundRequest.class))).thenReturn(refOk);
        assertEquals(GatewayRefundState.SUCCEEDED, gateway.refundOrder(refundCmd).state());

        // fund_change=N 查单尚未落账 -> PROCESSING；查单已成功 -> SUCCEEDED
        AlipayTradeRefundResponse refN = new AlipayTradeRefundResponse();
        refN.setCode("10000");
        refN.setFundChange("N");
        when(mockClient.execute(any(AlipayTradeRefundRequest.class))).thenReturn(refN);
        AlipayTradeFastpayRefundQueryResponse rqProcessing = new AlipayTradeFastpayRefundQueryResponse();
        rqProcessing.setCode("10000");
        rqProcessing.setRefundStatus("REFUND_PROCESSING");
        when(mockClient.execute(any(AlipayTradeFastpayRefundQueryRequest.class))).thenReturn(rqProcessing);
        assertEquals(GatewayRefundState.PROCESSING, gateway.refundOrder(refundCmd).state());

        AlipayTradeFastpayRefundQueryResponse rqSuccess = new AlipayTradeFastpayRefundQueryResponse();
        rqSuccess.setCode("10000");
        rqSuccess.setRefundStatus("REFUND_SUCCESS");
        rqSuccess.setRefundAmount("299.00");
        rqSuccess.setRefundSettlementId("SET_2");
        when(mockClient.execute(any(AlipayTradeFastpayRefundQueryRequest.class))).thenReturn(rqSuccess);
        assertEquals(GatewayRefundState.SUCCEEDED, gateway.refundOrder(refundCmd).state());

        // ACQ.TRADE_HAS_CLOSE 查单未成功 -> FAILED_TERMINAL；可重试 isp.* -> ServerException
        AlipayTradeRefundResponse refClosed = new AlipayTradeRefundResponse();
        refClosed.setCode("40004");
        refClosed.setSubCode("ACQ.TRADE_HAS_CLOSE");
        refClosed.setSubMsg("trade closed");
        when(mockClient.execute(any(AlipayTradeRefundRequest.class))).thenReturn(refClosed);
        AlipayTradeFastpayRefundQueryResponse rqEmpty = new AlipayTradeFastpayRefundQueryResponse();
        rqEmpty.setCode("10000");
        when(mockClient.execute(any(AlipayTradeFastpayRefundQueryRequest.class))).thenReturn(rqEmpty);
        assertEquals(GatewayRefundState.FAILED_TERMINAL, gateway.refundOrder(refundCmd).state());

        AlipayTradeRefundResponse refIsp = new AlipayTradeRefundResponse();
        refIsp.setCode("20000");
        refIsp.setSubCode("isp.unknow-error");
        when(mockClient.execute(any(AlipayTradeRefundRequest.class))).thenReturn(refIsp);
        assertThrows(ServerException.class, () -> gateway.refundOrder(refundCmd));

        when(mockClient.execute(any(AlipayTradeRefundRequest.class))).thenReturn(null);
        assertThrows(ServerException.class, () -> gateway.refundOrder(refundCmd));
        when(mockClient.execute(any(AlipayTradeRefundRequest.class))).thenThrow(new AlipayApiException("timeout"));
        assertThrows(ServerException.class, () -> gateway.refundOrder(refundCmd));

        GatewayRefundQueryCommand rqCmd = new GatewayRefundQueryCommand("BO_ALI_1", "T_1", "BR_1", null, 29900L);
        when(mockClient.execute(any(AlipayTradeFastpayRefundQueryRequest.class))).thenReturn(null);
        assertThrows(ServerException.class, () -> gateway.queryRefund(rqCmd));
        when(mockClient.execute(any(AlipayTradeFastpayRefundQueryRequest.class)))
                .thenThrow(new AlipayApiException("timeout"));
        assertThrows(ServerException.class, () -> gateway.queryRefund(rqCmd));
    }

    @Test
    void stripeGatewayCoversWebhookSignatureAndMockedClientOperations() throws Exception {
        BillingProperties unconfiguredProps = new BillingProperties();
        StripePaymentGateway unconfigured = new StripePaymentGateway(unconfiguredProps);
        assertThrows(WebhookVerificationException.class, () -> unconfigured.parseAndVerifyWebhook(
                new GatewayWebhookRequest("stripe", "{}".getBytes(StandardCharsets.UTF_8),
                        "application/json", "UTF-8", Map.of())));

        BillingProperties props = new BillingProperties();
        props.setEnabled(true);
        BillingProperties.Stripe cfg = props.getProviders().getStripe();
        cfg.setEnabled(true);
        cfg.setApiKey("sk_test_123");
        cfg.setWebhookSecret("whsec_test_secret_123456");
        cfg.setProxyUrl("socks5://127.0.0.1:7890");
        StripePaymentGateway gateway = new StripePaymentGateway(props);
        assertEquals(BillingCurrency.USD, gateway.currency());
        assertEquals(CheckoutType.REDIRECT_URL, gateway.checkoutType());
        assertTrue(gateway.supportsRemoteClose());
        assertTrue(gateway.guaranteesPreAuthRemoteClose());
        assertEquals(200, gateway.ackSuccess().httpStatus());
        assertTrue(gateway.ackFailure(400, "").body().contains("WEBHOOK_FAILED"));
        assertTrue(gateway.ackFailure(400, "BAD_SIG").body().contains("BAD_SIG"));
        assertEquals("socks5", gateway.validateProxyIfPresent().getScheme());

        // 1. Webhook HMAC-SHA256 验签：缺签名、坏签名、有效真实事件报文
        assertEquals("MISSING_SIGNATURE", assertThrows(WebhookVerificationException.class,
                () -> gateway.parseAndVerifyWebhook(new GatewayWebhookRequest(
                        "stripe", "{}".getBytes(StandardCharsets.UTF_8), "application/json", "UTF-8", Map.of())))
                .reasonCode());
        assertEquals("INVALID_SIGNATURE", assertThrows(WebhookVerificationException.class,
                () -> gateway.parseAndVerifyWebhook(new GatewayWebhookRequest(
                        "stripe", "{}".getBytes(StandardCharsets.UTF_8), "application/json", "UTF-8",
                        Map.of("stripe-signature", "t=1,v1=deadbeef"))))
                .reasonCode());

        long ts = Instant.now().getEpochSecond();
        String payload = "{\"id\":\"evt_live_1\",\"object\":\"event\",\"api_version\":\"" + com.stripe.Stripe.API_VERSION + "\","
                + "\"created\":" + ts + ",\"type\":\"checkout.session.completed\","
                + "\"data\":{\"object\":{\"id\":\"cs_live_1\",\"object\":\"checkout.session\","
                + "\"client_reference_id\":\"BO_STR_1\",\"payment_intent\":\"pi_live_1\","
                + "\"payment_status\":\"paid\",\"status\":\"complete\","
                + "\"amount_total\":4200,\"currency\":\"usd\","
                + "\"metadata\":{\"orderNo\":\"BO_STR_1\"}}}}";
        String sig = stripeSignatureHeader(ts, payload, cfg.getWebhookSecret());
        GatewayWebhookEvent verified = gateway.parseAndVerifyWebhook(new GatewayWebhookRequest(
                "stripe", payload.getBytes(StandardCharsets.UTF_8), "application/json", "UTF-8",
                Map.of("stripe-signature", sig)));
        assertEquals(GatewayWebhookAction.PAID, verified.action());
        assertEquals("BO_STR_1", verified.orderNo());
        assertEquals("pi_live_1", verified.providerTradeNo());
        assertEquals(4200L, verified.paidAmountMinor());

        // normalizeStripeEvent & toQueryResult 边界分支
        Event emptyEvent = mock(Event.class);
        assertThrows(WebhookVerificationException.class, () -> StripePaymentGateway.normalizeStripeEvent(emptyEvent));
        Event nonSession = mock(Event.class);
        when(nonSession.getId()).thenReturn("evt_other");
        when(nonSession.getType()).thenReturn("charge.updated");
        assertEquals(GatewayWebhookAction.IGNORED, StripePaymentGateway.normalizeStripeEvent(nonSession).action());
        assertEquals(GatewayWebhookAction.PAID,
                StripePaymentGateway.mapStripeEventToAction("checkout.session.async_payment_succeeded", "unpaid"));
        assertEquals(GatewayWebhookAction.CLOSED,
                StripePaymentGateway.mapStripeEventToAction("checkout.session.async_payment_failed", "unpaid"));
        assertEquals(Instant.ofEpochSecond(ts).plusSeconds(33L * 60L).getEpochSecond(),
                StripePaymentGateway.computeStripeExpiresAtEpochSeconds(null, Instant.ofEpochSecond(ts)));

        Session expiredSession = new Session();
        expiredSession.setId("cs_exp");
        expiredSession.setStatus("expired");
        expiredSession.setPaymentStatus("unpaid");
        assertEquals(GatewayPaymentState.CLOSED, StripePaymentGateway.toQueryResult(expiredSession).state());
        Session openSession = new Session();
        openSession.setId("cs_open");
        openSession.setStatus("open");
        openSession.setPaymentStatus("unpaid");
        assertEquals(GatewayPaymentState.PENDING, StripePaymentGateway.toQueryResult(openSession).state());
        Session paidNoPi = new Session();
        paidNoPi.setId("cs_nopi");
        paidNoPi.setStatus("complete");
        paidNoPi.setPaymentStatus("paid");
        paidNoPi.setAmountTotal(4200L);
        paidNoPi.setCurrency("usd");
        assertEquals("cs_nopi", StripePaymentGateway.toQueryResult(paidNoPi).providerTradeNo());

        // 2. Mock StripeClient：createCheckout / queryOrder / closeOrder / refundOrder / queryRefund
        StripeClient mockClient = mock(StripeClient.class);
        CheckoutService checkoutSvc = mock(CheckoutService.class);
        SessionService sessionSvc = mock(SessionService.class);
        RefundService refundSvc = mock(RefundService.class);
        when(mockClient.checkout()).thenReturn(checkoutSvc);
        when(checkoutSvc.sessions()).thenReturn(sessionSvc);
        when(mockClient.refunds()).thenReturn(refundSvc);
        ReflectionTestUtils.setField(gateway, "cachedClient", mockClient);

        GatewayCheckoutCommand checkoutCmd = new GatewayCheckoutCommand(
                "BO_STR_1", 100L, "Standard Monthly", BillingCurrency.USD, 4200L,
                LocalDateTime.now(ZoneId.of("Asia/Shanghai")).plusMinutes(40),
                "https://app.example.com/return", "https://app.example.com/cancel", null, "req-s1");
        Session createdSession = new Session();
        createdSession.setId("cs_created_1");
        createdSession.setUrl("https://checkout.stripe.com/c/pay/cs_created_1");
        doReturn(createdSession).when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        GatewayCheckoutResult created = gateway.createCheckout(checkoutCmd);
        assertEquals("cs_created_1", created.providerSessionId());

        doReturn(null).when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> gateway.createCheckout(checkoutCmd));
        doThrow(new InvalidRequestException("bad", null, "req", "invalid", 400, null))
                .when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertThrows(ClientException.class, () -> gateway.createCheckout(checkoutCmd));
        doThrow(new ApiException("500", "req", "err", 500, null))
                .when(sessionSvc).create(any(SessionCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> gateway.createCheckout(checkoutCmd));

        // queryOrder
        assertEquals(GatewayPaymentState.NOT_FOUND, gateway.queryOrder("BO_STR_1", " ", null).state());
        doReturn(null).when(sessionSvc).retrieve(eq("cs_1"), any(SessionRetrieveParams.class));
        assertEquals(GatewayPaymentState.NOT_FOUND, gateway.queryOrder("BO_STR_1", "cs_1", null).state());
        doReturn(expiredSession).when(sessionSvc).retrieve(eq("cs_1"), any(SessionRetrieveParams.class));
        assertEquals(GatewayPaymentState.CLOSED, gateway.queryOrder("BO_STR_1", "cs_1", null).state());
        doThrow(new InvalidRequestException("missing", null, "req", "resource_missing", 404, null))
                .when(sessionSvc).retrieve(eq("cs_1"), any(SessionRetrieveParams.class));
        assertEquals(GatewayPaymentState.NOT_FOUND, gateway.queryOrder("BO_STR_1", "cs_1", null).state());
        doThrow(new InvalidRequestException("bad", null, "req", "invalid", 400, null))
                .when(sessionSvc).retrieve(eq("cs_1"), any(SessionRetrieveParams.class));
        assertThrows(ServerException.class, () -> gateway.queryOrder("BO_STR_1", "cs_1", null));
        doThrow(new ApiException("503", "req", "err", 503, null))
                .when(sessionSvc).retrieve(eq("cs_1"), any(SessionRetrieveParams.class));
        assertThrows(ServerException.class, () -> gateway.queryOrder("BO_STR_1", "cs_1", null));

        // closeOrder
        assertEquals(GatewayCloseOutcome.CLOSED_CONFIRMED, gateway.closeOrder("BO_STR_1", ""));
        doReturn(expiredSession).when(sessionSvc).expire("cs_1");
        assertEquals(GatewayCloseOutcome.CLOSED_CONFIRMED, gateway.closeOrder("BO_STR_1", "cs_1"));
        doReturn(openSession).when(sessionSvc).expire("cs_1");
        assertEquals(GatewayCloseOutcome.FAILED, gateway.closeOrder("BO_STR_1", "cs_1"));
        doThrow(new ApiException("err", "req", "err", 400, null)).when(sessionSvc).expire("cs_1");
        assertEquals(GatewayCloseOutcome.FAILED, gateway.closeOrder("BO_STR_1", "cs_1"));

        // refundOrder：pi_ / ch_ / cs_ 解析 / 无目标 / charge_already_refunded / 限流 / 终态 / 重试
        Refund okRefund = new Refund();
        okRefund.setId("re_ok_1");
        okRefund.setStatus("succeeded");
        okRefund.setAmount(4200L);
        okRefund.setCreated(ts);
        okRefund.setMetadata(Map.of("refundNo", "BR_S1"));
        doReturn(okRefund).when(refundSvc).create(any(RefundCreateParams.class), any(RequestOptions.class));

        GatewayRefundCommand piCmd = new GatewayRefundCommand(
                "BO_STR_1", "cs_1", "pi_1", "BR_S1", BillingCurrency.USD, 4200L, "LATE_PAID");
        assertEquals(GatewayRefundState.SUCCEEDED, gateway.refundOrder(piCmd).state());

        GatewayRefundCommand chCmd = new GatewayRefundCommand(
                "BO_STR_1", "cs_1", "ch_1", "BR_S1", BillingCurrency.USD, 4200L, "LATE_PAID");
        assertEquals(GatewayRefundState.SUCCEEDED, gateway.refundOrder(chCmd).state());

        Session sessionWithPi = new Session();
        sessionWithPi.setId("cs_resolve");
        sessionWithPi.setPaymentIntent("pi_from_session");
        doReturn(sessionWithPi).when(sessionSvc).retrieve(eq("cs_resolve"), any(SessionRetrieveParams.class));
        GatewayRefundCommand csCmd = new GatewayRefundCommand(
                "BO_STR_1", "cs_resolve", "cs_resolve", "BR_S1", BillingCurrency.USD, 4200L, "LATE_PAID");
        assertEquals(GatewayRefundState.SUCCEEDED, gateway.refundOrder(csCmd).state());

        GatewayRefundCommand badTargetCmd = new GatewayRefundCommand(
                "BO_STR_1", null, "unknown_id", "BR_S1", BillingCurrency.USD, 4200L, "LATE_PAID");
        assertEquals(GatewayRefundState.FAILED_TERMINAL, gateway.refundOrder(badTargetCmd).state());

        doThrow(new RateLimitException("429", "req", "rate_limit", null, 429, null))
                .when(refundSvc).create(any(RefundCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> gateway.refundOrder(piCmd));

        // charge_already_refunded 走 queryRefund 命中已成功退款
        StripeCollection<Refund> listCol = new StripeCollection<>();
        listCol.setData(List.of(okRefund));
        doReturn(listCol).when(refundSvc).list(any(RefundListParams.class));
        doThrow(new InvalidRequestException("dup", null, "req", "charge_already_refunded", 400, null))
                .when(refundSvc).create(any(RefundCreateParams.class), any(RequestOptions.class));
        assertEquals(GatewayRefundState.SUCCEEDED, gateway.refundOrder(piCmd).state());

        doThrow(new AuthenticationException("auth", "req", "auth", 401))
                .when(refundSvc).create(any(RefundCreateParams.class), any(RequestOptions.class));
        assertEquals(GatewayRefundState.FAILED_TERMINAL, gateway.refundOrder(piCmd).state());
        doThrow(new CardException("card", "req", "card_err", null, null, null, 402, null))
                .when(refundSvc).create(any(RefundCreateParams.class), any(RequestOptions.class));
        assertEquals(GatewayRefundState.FAILED_TERMINAL, gateway.refundOrder(piCmd).state());
        doThrow(new ApiException("502", "req", "err", 502, null))
                .when(refundSvc).create(any(RefundCreateParams.class), any(RequestOptions.class));
        assertThrows(ServerException.class, () -> gateway.refundOrder(piCmd));

        // queryRefund：按 providerRefundNo / 按 ch_ 列表 / 未命中 / 404 / 400 / 429 / 500
        doReturn(okRefund).when(refundSvc).retrieve("re_ok_1");
        assertEquals(GatewayRefundState.SUCCEEDED, gateway.queryRefund(
                new GatewayRefundQueryCommand("BO_STR_1", "pi_1", "BR_S1", "re_ok_1", 4200L)).state());
        assertEquals(GatewayRefundState.SUCCEEDED, gateway.queryRefund(
                new GatewayRefundQueryCommand("BO_STR_1", "ch_1", "BR_S1", null, 4200L)).state());
        assertEquals(GatewayRefundState.NOT_FOUND, gateway.queryRefund(
                new GatewayRefundQueryCommand("BO_STR_1", "pi_1", "BR_OTHER", null, 4200L)).state());
        assertEquals(GatewayRefundState.FAILED_TERMINAL, gateway.queryRefund(
                new GatewayRefundQueryCommand("BO_STR_1", "bad_target", "BR_S1", null, 4200L)).state());

        doThrow(new InvalidRequestException("404", null, "req", "missing", 404, null))
                .when(refundSvc).retrieve(anyString());
        assertEquals(GatewayRefundState.NOT_FOUND, gateway.queryRefund(
                new GatewayRefundQueryCommand("BO_STR_1", "pi_1", "BR_S1", "re_404", 4200L)).state());
        doThrow(new InvalidRequestException("400", null, "req", "invalid", 400, null))
                .when(refundSvc).retrieve(anyString());
        assertEquals(GatewayRefundState.FAILED_TERMINAL, gateway.queryRefund(
                new GatewayRefundQueryCommand("BO_STR_1", "pi_1", "BR_S1", "re_400", 4200L)).state());
        doThrow(new RateLimitException("429", "req", "rate_limit", null, 429, null))
                .when(refundSvc).retrieve(anyString());
        assertThrows(ServerException.class, () -> gateway.queryRefund(
                new GatewayRefundQueryCommand("BO_STR_1", "pi_1", "BR_S1", "re_429", 4200L)));
        doThrow(new ApiException("500", "req", "err", 500, null))
                .when(refundSvc).retrieve(anyString());
        assertThrows(ServerException.class, () -> gateway.queryRefund(
                new GatewayRefundQueryCommand("BO_STR_1", "pi_1", "BR_S1", "re_500", 4200L)));
    }

    @Test
    void formUrlEncodedDecoderAndGatewayRegistryCoverEdgeCases() {
        // 1. FormUrlEncodedDecoder：空输入、非法/空白字符集回退 UTF-8、空片段、无等号键、多值逗号合并、字段数超限
        assertTrue(FormUrlEncodedDecoder.decode(null, "UTF-8").isEmpty());
        assertTrue(FormUrlEncodedDecoder.decode(new byte[0], null).isEmpty());
        Map<String, String> decoded = FormUrlEncodedDecoder.decode(
                "a=1&&flag&k=v1&k=v2".getBytes(StandardCharsets.UTF_8), "INVALID-CHARSET-XYZ");
        assertEquals("1", decoded.get("a"));
        assertEquals("", decoded.get("flag"));
        assertEquals("v1,v2", decoded.get("k"));
        assertEquals("ok", FormUrlEncodedDecoder.decode("x=ok".getBytes(StandardCharsets.UTF_8), "   ").get("x"));

        StringBuilder tooMany = new StringBuilder();
        for (int i = 0; i < 129; i++) {
            if (i > 0) {
                tooMany.append('&');
            }
            tooMany.append('f').append(i).append('=').append(i);
        }
        assertThrows(IllegalArgumentException.class,
                () -> FormUrlEncodedDecoder.decode(tooMany.toString().getBytes(StandardCharsets.UTF_8), "UTF-8"));

        // 2. BillingGatewayRegistry：null 构造、过滤无 provider、启用/禁用查找、结算通道查找
        var emptyRegistry = new com.yonagi.verse.modules.billing.service.BillingGatewayRegistry(null);
        assertTrue(emptyRegistry.allGateways().isEmpty());
        assertTrue(emptyRegistry.checkoutEnabledGateways().isEmpty());
        assertThrows(ClientException.class, () -> emptyRegistry.requireCheckoutGateway(null));
        assertNull(emptyRegistry.findSettlementGateway(null));

        com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway disabledGw =
                mock(com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway.class);
        when(disabledGw.provider()).thenReturn(com.yonagi.verse.modules.billing.domain.PaymentProviderType.ALIPAY);
        when(disabledGw.isCheckoutEnabled()).thenReturn(false);
        when(disabledGw.isSettlementConfigured()).thenReturn(false);

        com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway activeGw =
                mock(com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway.class);
        when(activeGw.provider()).thenReturn(com.yonagi.verse.modules.billing.domain.PaymentProviderType.STRIPE);
        when(activeGw.isCheckoutEnabled()).thenReturn(true);
        when(activeGw.isSettlementConfigured()).thenReturn(true);

        com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway nullProviderGw =
                mock(com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway.class);
        when(nullProviderGw.provider()).thenReturn(null);

        var registry = new com.yonagi.verse.modules.billing.service.BillingGatewayRegistry(
                List.of(disabledGw, activeGw, nullProviderGw));
        assertEquals(3, registry.allGateways().size());
        assertEquals(1, registry.checkoutEnabledGateways().size());
        assertThrows(ClientException.class,
                () -> registry.requireCheckoutGateway(com.yonagi.verse.modules.billing.domain.PaymentProviderType.ALIPAY));
        assertEquals(activeGw, registry.requireCheckoutGateway(com.yonagi.verse.modules.billing.domain.PaymentProviderType.STRIPE));
        assertNull(registry.findSettlementGateway(com.yonagi.verse.modules.billing.domain.PaymentProviderType.ALIPAY));
        assertEquals(activeGw, registry.findSettlementGateway(com.yonagi.verse.modules.billing.domain.PaymentProviderType.STRIPE));
    }

    private static GatewayWebhookRequest signedAlipayWebhook(Map<String, String> params, String privateKeyBase64)
            throws Exception {
        Map<String, String> toSign = new LinkedHashMap<>(params);
        toSign.remove("sign");
        toSign.remove("sign_type");
        String content = AlipaySignature.getSignContent(toSign);
        String sign = AlipaySignature.rsaSign(content, privateKeyBase64, "UTF-8", "RSA2");
        Map<String, String> full = new LinkedHashMap<>(params);
        full.put("sign", sign);
        return new GatewayWebhookRequest(
                "alipay", encodeForm(full), "application/x-www-form-urlencoded", "UTF-8", Map.of());
    }

    private static byte[] encodeForm(Map<String, String> params) {
        String encoded = params.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                        + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        return encoded.getBytes(StandardCharsets.UTF_8);
    }

    private static String stripeSignatureHeader(long timestamp, String payload, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + payload).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest);
    }
}
