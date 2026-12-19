package com.yonagi.verse.modules.billing.infra.provider;

import com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse;
import com.alipay.api.response.AlipayTradeRefundResponse;
import com.stripe.exception.IdempotencyException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.RateLimitException;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Refund;
import com.stripe.model.checkout.Session;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.domain.gateway.WebhookVerificationException;
import com.yonagi.verse.modules.billing.infra.adapter.BillingCheckoutCapabilityAdapter;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
    }
}
