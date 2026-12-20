package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingRemoteUnbindMode;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCloseOutcome;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayInvoiceQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionWebhookData;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAck;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingPromoUsageMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderCreateReqDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingProvidersRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCancelReqDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCurrentRespDTO;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 补齐自动续费编排层覆盖率：Webhook、OrderService、FulfillmentCoordinator、SubscriptionService、SyncService、Registry 与 UnbindExecutor。
 */
class BillingAutoRenewOrchestrationTest {

    @Test
    void webhookServiceCoversParseErrorSubscriptionEventsClosedAlipayCycleAndSideEffects() {
        BillingGatewayRegistry registry = mock(BillingGatewayRegistry.class);
        BillingOrderTxService orderTx = mock(BillingOrderTxService.class);
        BillingFulfillmentCoordinator fulfillment = mock(BillingFulfillmentCoordinator.class);
        BillingRefundCoordinator refund = mock(BillingRefundCoordinator.class);
        BillingSubscriptionTxService subTx = mock(BillingSubscriptionTxService.class);
        BillingSubscriptionRenewalExecutor renewalExec = mock(BillingSubscriptionRenewalExecutor.class);
        BillingSubscriptionNoticeService noticeSvc = mock(BillingSubscriptionNoticeService.class);
        BillingRemoteUnbindExecutor unbindExec = mock(BillingRemoteUnbindExecutor.class);
        TenantPlanFulfillmentPort tenantFulfill = mock(TenantPlanFulfillmentPort.class);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();

        BillingWebhookService svc = new BillingWebhookService(
                registry, orderTx, fulfillment, refund, meters,
                subTx, renewalExec, noticeSvc, unbindExec, tenantFulfill);

        RecurringPaymentGateway gw = mock(RecurringPaymentGateway.class);
        when(registry.findSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(gw);
        when(registry.findSettlementGateway(PaymentProviderType.ALIPAY)).thenReturn(gw);
        when(gw.ackSuccess()).thenReturn(new GatewayWebhookAck(200, "application/json", "{\"ok\":true}"));
        when(gw.ackFailure(500, "WEBHOOK_PARSE_ERROR"))
                .thenReturn(new GatewayWebhookAck(500, "application/json", "{\"err\":true}"));

        GatewayWebhookRequest req = new GatewayWebhookRequest(
                "stripe", "{}".getBytes(StandardCharsets.UTF_8), "application/json", "sig", Map.of());

        // 1. parseAndVerifyWebhook 抛 RuntimeException -> 500 WEBHOOK_PARSE_ERROR
        doThrow(new IllegalStateException("deser mismatch")).when(gw).parseAndVerifyWebhook(req);
        assertEquals(500, svc.handleWebhook(req).httpStatus());

        // 2. COMPLETED_NO_FULFILL：含 unbindSubscriptionNo + 支付宝周期单 TRADE_CLOSED 联动失败确认
        GatewayWebhookRequest aliReq = new GatewayWebhookRequest(
                "alipay", "{}".getBytes(StandardCharsets.UTF_8), "application/x-www-form-urlencoded", null, Map.of());
        BillingOrderDO aliCycleOrder = new BillingOrderDO();
        aliCycleOrder.setOrderNo("BO_AC");
        aliCycleOrder.setOrderSource(BillingOrderSource.AUTO_RENEW_CYCLE.name());
        aliCycleOrder.setSubscriptionNo("SUB_AC");
        GatewayWebhookEvent closedEvt = new GatewayWebhookEvent(
                "e_cl", "TRADE_CLOSED", GatewayWebhookAction.CLOSED,
                "BO_AC", null, null, null, null, null, "{}", null);
        when(gw.parseAndVerifyWebhook(aliReq)).thenReturn(closedEvt);
        when(orderTx.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(closedEvt), anyString()))
                .thenReturn(BillingOrderTxService.WebhookTxResult.completedNoFulfill(
                        1L, aliCycleOrder, "SUB_U1", true));
        assertEquals(200, svc.handleWebhook(aliReq).httpStatus());
        verify(unbindExec).executeUnbindBySubscriptionNo("SUB_U1");
        verify(renewalExec).onAlipayCycleFailureConfirmed("SUB_AC", "TRADE_CLOSED", "支付宝周期扣款交易关闭");

        // 3. REFUND_REQUIRED 同时携带 unbindSubscriptionNo + refundId
        when(orderTx.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(closedEvt), anyString()))
                .thenReturn(BillingOrderTxService.WebhookTxResult.refundAction(
                        2L, aliCycleOrder, 66L, "MISMATCH", "SUB_U2"));
        assertEquals(200, svc.handleWebhook(aliReq).httpStatus());
        verify(unbindExec).executeUnbindBySubscriptionNo("SUB_U2");
        verify(refund).executeRefundIfEnabled(66L);

        // 4. SUBSCRIPTION_EVENT 全 5 类事件 + null subData + 副作用异常隔离
        when(orderTx.recordWebhookAndApplyTx(any(), any(), anyString()))
                .thenReturn(BillingOrderTxService.WebhookTxResult.subscriptionEvent(3L));

        GatewayWebhookEvent noData = new GatewayWebhookEvent("e_nd", "sub",
                GatewayWebhookAction.SUBSCRIPTION_UPDATED, null, null, null, null, null, null, "{}", null);
        org.mockito.Mockito.doReturn(noData).when(gw).parseAndVerifyWebhook(req);
        assertEquals(200, svc.handleWebhook(req).httpStatus());
        verify(orderTx).markWebhookEventProcessedTx(3L, null, "NO_SUB_DATA");

        GatewaySubscriptionWebhookData sData = new GatewaySubscriptionWebhookData(
                "SUB_1", "sub_1", "cus_1", "in_1", "subscription_cycle",
                null, null, false, "active", null, null, true);

        // 4.1 SUBSCRIPTION_SIGNED / RENEWAL_PAID / RENEWAL_FAILED
        for (GatewayWebhookAction act : List.of(
                GatewayWebhookAction.SUBSCRIPTION_SIGNED,
                GatewayWebhookAction.SUBSCRIPTION_RENEWAL_PAID,
                GatewayWebhookAction.SUBSCRIPTION_RENEWAL_FAILED)) {
            GatewayWebhookEvent evt = new GatewayWebhookEvent("e_" + act, act.name(), act,
                    null, null, null, null, null, null, "{}", sData);
            when(gw.parseAndVerifyWebhook(req)).thenReturn(evt);
            assertEquals(200, svc.handleWebhook(req).httpStatus());
        }
        verify(renewalExec).handleAlipaySignedAndInitialCharge("SUB_1", "sub_1", "cus_1");
        verify(renewalExec).handleStripeRenewalPaidWebhook(any());
        verify(renewalExec).handleStripeRenewalFailedWebhook(any());

        // 4.2 SUBSCRIPTION_UPDATED -> FORCE_IMMEDIATE_UNBIND
        BillingSubscriptionDO sub1 = new BillingSubscriptionDO();
        sub1.setSubscriptionNo("SUB_1");
        sub1.setTenantId(100L);
        GatewayWebhookEvent updEvt = new GatewayWebhookEvent("e_upd", "customer.subscription.updated",
                GatewayWebhookAction.SUBSCRIPTION_UPDATED, null, null, null, null, null, null, "{}", sData);
        when(gw.parseAndVerifyWebhook(req)).thenReturn(updEvt);
        when(subTx.handleProviderSubscriptionSyncTx(PaymentProviderType.STRIPE, "SUB_1", "sub_1", false, false, true))
                .thenReturn(BillingSubscriptionTxService.ProviderSyncResult.forceImmediateUnbind(sub1));
        assertEquals(200, svc.handleWebhook(req).httpStatus());
        verify(unbindExec).executeUnbindBySubscriptionNo("SUB_1");

        // 4.3 SUBSCRIPTION_DELETED -> UNBOUND_BY_PROVIDER（含 clearGrace 与 notice 异常隔离）
        GatewayWebhookEvent delEvt = new GatewayWebhookEvent("e_del", "customer.subscription.deleted",
                GatewayWebhookAction.SUBSCRIPTION_DELETED, null, null, null, null, null, null, "{}", sData);
        when(gw.parseAndVerifyWebhook(req)).thenReturn(delEvt);
        when(subTx.handleProviderSubscriptionSyncTx(PaymentProviderType.STRIPE, "SUB_1", "sub_1", true, true, false))
                .thenReturn(BillingSubscriptionTxService.ProviderSyncResult.unboundByProvider(sub1, true));
        doThrow(new RuntimeException("grace err")).when(tenantFulfill).updatePlanGraceUntil(100L, null);
        doThrow(new RuntimeException("notice err")).when(noticeSvc)
                .dispatchSubscriptionUnboundNotice(sub1, BillingSubscriptionCancelSource.PROVIDER_USER, null);
        assertEquals(200, svc.handleWebhook(req).httpStatus());
    }

    @Test
    void orderServiceCoversListProvidersAutoRenewAndCreateAutoRenewCheckoutPaths() throws Exception {
        BillingProperties props = new BillingProperties();
        props.setEnabled(true);
        props.setReturnBaseUrl("https://app.verse.example");
        props.setNotifyBaseUrl("https://api.verse.example");

        RecurringPaymentGateway alipayGw = mock(RecurringPaymentGateway.class);
        when(alipayGw.provider()).thenReturn(PaymentProviderType.ALIPAY);
        when(alipayGw.currency()).thenReturn(BillingCurrency.CNY);
        when(alipayGw.checkoutType()).thenReturn(CheckoutType.REDIRECT_URL);
        when(alipayGw.isCheckoutEnabled()).thenReturn(true);
        when(alipayGw.isSettlementConfigured()).thenReturn(true);
        when(alipayGw.isAutoRenewEnabled()).thenReturn(true);
        when(alipayGw.autoRenewSignMode()).thenReturn("SIGN_THEN_PAY");

        PaymentGateway plainGw = mock(PaymentGateway.class);
        when(plainGw.provider()).thenReturn(PaymentProviderType.STRIPE);
        when(plainGw.currency()).thenReturn(BillingCurrency.USD);
        when(plainGw.checkoutType()).thenReturn(CheckoutType.REDIRECT_URL);
        when(plainGw.isCheckoutEnabled()).thenReturn(true);
        when(plainGw.isSettlementConfigured()).thenReturn(true);

        // 同时覆盖 BillingGatewayRegistry 全部方法
        BillingGatewayRegistry registry = new BillingGatewayRegistry(List.of(alipayGw, plainGw));
        assertEquals(alipayGw, registry.requireRecurringCheckoutGateway(PaymentProviderType.ALIPAY));
        assertEquals(alipayGw, registry.findRecurringSettlementGateway(PaymentProviderType.ALIPAY));
        assertNull(registry.findRecurringSettlementGateway(PaymentProviderType.STRIPE));
        assertEquals(BillingErrorCodeEnum.BILLING_AUTO_RENEW_UNAVAILABLE.code(),
                assertThrows(ClientException.class,
                        () -> registry.requireRecurringCheckoutGateway(PaymentProviderType.STRIPE)).getErrorCode());

        BillingOrderTxService txSvc = mock(BillingOrderTxService.class);
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingRefundMapper refundMapper = mock(BillingRefundMapper.class);
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.increment(anyString())).thenReturn(1L);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(2L, TimeUnit.SECONDS)).thenReturn(true);
        BillingSubscriptionTxService subTx = mock(BillingSubscriptionTxService.class);

        BillingOrderService orderSvc = new BillingOrderService(
                props, registry, txSvc, orderMapper, refundMapper, tenantAccess,
                redis, redisson, new SimpleMeterRegistry(), subTx);

        // 1. listProviders 包含自动续费能力与首月 88 折展示价
        BillingProvidersRespDTO provs = orderSvc.listProviders();
        assertTrue(provs.getEnabled());
        assertTrue(provs.getProviders().get(0).getAutoRenewSupported());
        assertEquals("SIGN_THEN_PAY", provs.getProviders().get(0).getAutoRenewSignMode());
        assertFalse(provs.getProviders().get(1).getAutoRenewSupported());

        UserContext actor = new UserContext().setUserId(10L).setCurrentTenantId(100L).setRole("ADMIN");
        // 2. autoRenew + YEARLY -> BILLING_AUTO_RENEW_CYCLE_UNSUPPORTED
        BillingOrderCreateReqDTO badCycle = new BillingOrderCreateReqDTO();
        badCycle.setOrderType("UPGRADE");
        badCycle.setTargetPlan("STANDARD");
        badCycle.setBillingCycle("YEARLY");
        badCycle.setProvider("ALIPAY");
        badCycle.setExpectedPlanVersion("1");
        badCycle.setClientRequestId("req-bad-yr");
        badCycle.setAutoRenew(true);
        assertEquals(BillingErrorCodeEnum.BILLING_AUTO_RENEW_CYCLE_UNSUPPORTED.code(),
                assertThrows(ClientException.class, () -> orderSvc.createOrder(actor, badCycle)).getErrorCode());

        // 3. autoRenew + MONTHLY + ALIPAY 正常签约建单（含 notifyUrl、首月 88 折、回写 recordPendingCheckoutTx）
        BillingOrderCreateReqDTO okReq = new BillingOrderCreateReqDTO();
        okReq.setOrderType("UPGRADE");
        okReq.setTargetPlan("STANDARD");
        okReq.setBillingCycle("MONTHLY");
        okReq.setProvider("ALIPAY");
        okReq.setExpectedPlanVersion("1");
        okReq.setClientRequestId("req-ar-ok");
        okReq.setAutoRenew(true);

        BillingOrderDO initOrder = new BillingOrderDO();
        initOrder.setOrderNo("BO_AR_1");
        initOrder.setTenantId(100L);
        initOrder.setOperatorId(10L);
        initOrder.setProvider("ALIPAY");
        initOrder.setCurrency("CNY");
        initOrder.setOrderType("UPGRADE");
        initOrder.setOrderSource("AUTO_RENEW_INITIAL");
        initOrder.setTargetPlanTier("STANDARD");
        initOrder.setBillingCycle("MONTHLY");
        initOrder.setAmountMinor(26312L);
        initOrder.setOriginalAmountMinor(29900L);
        initOrder.setDiscountCode(BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88);
        initOrder.setSubscriptionNo("SUB_AR_1");
        initOrder.setStatus("INIT");
        initOrder.setExpiresAt(LocalDateTime.now().plusMinutes(30));
        initOrder.setVersion(0L);
        BillingSubscriptionDO initSub = new BillingSubscriptionDO();
        initSub.setSubscriptionNo("SUB_AR_1");
        initSub.setVersion(0L);
        initSub.setCreateTime(LocalDateTime.of(2026, 12, 20, 10, 0));

        BillingOrderDO pendingOrder = new BillingOrderDO();
        pendingOrder.setOrderNo("BO_AR_1");
        pendingOrder.setTenantId(100L);
        pendingOrder.setProvider("ALIPAY");
        pendingOrder.setCurrency("CNY");
        pendingOrder.setAmountMinor(26312L);
        pendingOrder.setOriginalAmountMinor(29900L);
        pendingOrder.setStatus("PENDING");
        pendingOrder.setCheckoutPayload("https://alipay/sign");

        when(txSvc.createInitOrderTx(eq(actor), eq(100L), eq(BillingOrderType.UPGRADE), eq(TenantPlanTier.STANDARD),
                eq(com.yonagi.verse.modules.billing.domain.BillingCycle.MONTHLY), eq(PaymentProviderType.ALIPAY),
                eq(BillingCurrency.CNY), eq(1L), eq("req-ar-ok"), eq(true)))
                .thenReturn(new BillingOrderTxService.CreateInitResult(initOrder, true, initSub, "cus_r"));
        when(alipayGw.createSubscriptionCheckout(any(GatewaySubscriptionCheckoutCommand.class)))
                .thenReturn(new GatewaySubscriptionCheckoutResult(
                        "SUB_AR_1", "2088", CheckoutType.REDIRECT_URL, "https://alipay/sign"));
        when(txSvc.markPendingTx(eq("BO_AR_1"), eq(0L), eq("SUB_AR_1"),
                eq(CheckoutType.REDIRECT_URL), eq("https://alipay/sign"), any())).thenReturn(pendingOrder);

        BillingOrderDetailRespDTO created = orderSvc.createOrder(actor, okReq);
        assertEquals("PENDING", created.getStatus());
        ArgumentCaptor<GatewaySubscriptionCheckoutCommand> cmdCap =
                ArgumentCaptor.forClass(GatewaySubscriptionCheckoutCommand.class);
        verify(alipayGw).createSubscriptionCheckout(cmdCap.capture());
        assertTrue(cmdCap.getValue().notifyUrl().endsWith("/api/v1/billing/webhooks/alipay"));
        verify(subTx).recordPendingCheckoutTx(eq("SUB_AR_1"), eq(0L), eq("2088"), any());

        // 4. createSubscriptionCheckout 抛 ClientException / ServerException / RuntimeException
        doThrow(new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST))
                .when(alipayGw).createSubscriptionCheckout(any());
        assertThrows(ClientException.class, () -> orderSvc.createOrder(actor, okReq));
        verify(txSvc).markInitFailedTx("BO_AR_1", 0L, BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code());
        verify(subTx).markSignFailedIfPendingTx("SUB_AR_1", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED);

        doThrow(new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR))
                .when(alipayGw).createSubscriptionCheckout(any());
        assertThrows(ServerException.class, () -> orderSvc.createOrder(actor, okReq));

        doThrow(new IllegalStateException("boom")).when(alipayGw).createSubscriptionCheckout(any());
        assertThrows(ServerException.class, () -> orderSvc.createOrder(actor, okReq));

        // 5. BillingOrderViewMapper 边界（originalAmountMinor=null / amountMinor=0 / orderSource=null）
        BillingOrderDO zeroOrd = new BillingOrderDO();
        zeroOrd.setOrderNo("BO_0");
        zeroOrd.setTenantId(1L);
        zeroOrd.setAmountMinor(0L);
        zeroOrd.setStatus("INIT");
        BillingOrderDetailRespDTO zeroDto = BillingOrderViewMapper.toDetail(zeroOrd, false, LocalDateTime.now());
        assertEquals("MANUAL", zeroDto.getOrderSource());
        assertEquals("0.00", zeroDto.getDisplayAmount());
        assertEquals("0.00", zeroDto.getOriginalDisplayAmount());
    }

    @Test
    void fulfillmentCoordinatorSubscriptionServiceSyncServiceAndRemoteUnbindEdgePaths() {
        // 1. BillingFulfillmentCoordinator：ObjectProvider + tx3Template + 本地订阅回填 + Stripe Invoice 补齐 + Alipay 到期计算
        TenantPlanFulfillmentPort fulfillPort = mock(TenantPlanFulfillmentPort.class);
        BillingOrderTxService orderTx = mock(BillingOrderTxService.class);
        BillingRefundCoordinator refundCoord = mock(BillingRefundCoordinator.class);
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingSubscriptionTxService subTx = mock(BillingSubscriptionTxService.class);
        BillingRemoteUnbindExecutor unbindExec = mock(BillingRemoteUnbindExecutor.class);
        BillingGatewayRegistry registry = mock(BillingGatewayRegistry.class);
        RecurringPaymentGateway stripeGw = mock(RecurringPaymentGateway.class);
        when(registry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(stripeGw);

        PlatformTransactionManager txMgr = mock(PlatformTransactionManager.class);
        when(txMgr.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        @SuppressWarnings("unchecked")
        ObjectProvider<BillingGatewayRegistry> regProvider = mock(ObjectProvider.class);
        when(regProvider.getIfAvailable()).thenReturn(registry);
        @SuppressWarnings("unchecked")
        ObjectProvider<PlatformTransactionManager> txProvider = mock(ObjectProvider.class);
        when(txProvider.getIfAvailable()).thenReturn(txMgr);

        BillingFulfillmentCoordinator coord = new BillingFulfillmentCoordinator(
                fulfillPort, orderTx, refundCoord, orderMapper, subMapper, subTx, unbindExec,
                regProvider, txProvider);

        // Stripe AUTO_RENEW_CYCLE：从本地 subscriptionMapper 补齐 subId/custId，从 queryInvoice 补齐 periodStart/End
        BillingOrderDO strCycle = new BillingOrderDO();
        strCycle.setOrderNo("BO_SC");
        strCycle.setTenantId(100L);
        strCycle.setOperatorId(10L);
        strCycle.setOrderType("RENEW");
        strCycle.setOrderSource("AUTO_RENEW_CYCLE");
        strCycle.setTargetPlanTier("STANDARD");
        strCycle.setBillingCycle("MONTHLY");
        strCycle.setProvider("STRIPE");
        strCycle.setSubscriptionNo("SUB_SC");
        strCycle.setProviderInvoiceId("in_sc");
        strCycle.setStatus("PAID");
        strCycle.setVersion(1L);

        BillingSubscriptionDO localSub = new BillingSubscriptionDO();
        localSub.setSubscriptionNo("SUB_SC");
        localSub.setProviderSubscriptionId("sub_local");
        localSub.setProviderCustomerId("cus_local");
        when(subMapper.selectBySubscriptionNo("SUB_SC")).thenReturn(localSub);
        LocalDateTime invStart = LocalDateTime.of(2026, 12, 20, 10, 0);
        LocalDateTime invEnd = LocalDateTime.of(2027, 1, 20, 10, 0);
        when(stripeGw.queryInvoice("in_sc")).thenReturn(new GatewayInvoiceQueryResult(
                GatewayInvoiceQueryResult.InvoiceState.PAID, "in_sc", "pi_sc", 4200L, "USD",
                invStart, invStart, invEnd, "paid"));
        TenantPlanFulfillmentResult okRes = TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.STANDARD, TenantPlanTier.STANDARD, 2L, invEnd);
        when(fulfillPort.fulfillPaidOrder(any())).thenReturn(okRes);
        when(orderTx.markFulfilledTx("BO_SC", 1L, null)).thenReturn(strCycle);
        when(subTx.onOrderFulfilledTx(eq(strCycle), eq(okRes), eq("sub_local"),
                eq("cus_local"), eq(invStart), eq(invEnd)))
                .thenReturn(List.of());
        coord.fulfillPaidOrder(strCycle, null, null);
        verify(subTx).onOrderFulfilledTx(eq(strCycle), eq(okRes), eq("sub_local"),
                eq("cus_local"), eq(invStart), eq(invEnd));

        // Alipay AUTO_RENEW_INITIAL & AUTO_RENEW_CYCLE 权威到期计算（含过期基准回退 now）
        BillingOrderDO aliInit = new BillingOrderDO();
        aliInit.setOrderNo("BO_AI");
        aliInit.setTenantId(100L);
        aliInit.setOrderType("UPGRADE");
        aliInit.setOrderSource("AUTO_RENEW_INITIAL");
        aliInit.setTargetPlanTier("STANDARD");
        aliInit.setBillingCycle("MONTHLY");
        aliInit.setProvider("ALIPAY");
        aliInit.setSubscriptionNo("SUB_AI");
        aliInit.setStatus("PAID");
        aliInit.setVersion(1L);
        BillingSubscriptionDO aliSub = new BillingSubscriptionDO();
        aliSub.setSubscriptionNo("SUB_AI");
        aliSub.setCreateTime(LocalDateTime.of(2026, 12, 20, 1, 0));
        aliSub.setNextBillingAt(LocalDateTime.of(2020, 1, 1, 9, 0));
        aliSub.setBillingAnchorDay(15);
        when(subMapper.selectBySubscriptionNo("SUB_AI")).thenReturn(aliSub);
        when(orderTx.markFulfilledTx("BO_AI", 1L, null)).thenReturn(aliInit);
        when(subTx.onOrderFulfilledTx(eq(aliInit), any(), any(), any(), any(), any())).thenReturn(List.of());
        coord.fulfillPaidOrder(aliInit, null);

        aliInit.setOrderSource("AUTO_RENEW_CYCLE");
        coord.fulfillPaidOrder(aliInit, null);

        // 2. BillingSubscriptionService 边界分支
        BillingProperties props = new BillingProperties();
        props.setReturnBaseUrl("https://app.verse.example");
        BillingPromoUsageMapper promoMapper = mock(BillingPromoUsageMapper.class);
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
        UserDirectoryPort userDir = mock(UserDirectoryPort.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> vOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(vOps);

        BillingSubscriptionService subSvc = new BillingSubscriptionService(
                props, subMapper, promoMapper, subTx, unbindExec, registry,
                tenantAccess, fulfillPort, userDir, redis);

        assertEquals(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(),
                assertThrows(ClientException.class, () -> subSvc.getCurrentSubscription(null)).getErrorCode());

        UserContext actor = new UserContext().setUserId(10L).setCurrentTenantId(100L).setRole("ADMIN");
        TenantAccessPort.TenantSnapshot personal = new TenantAccessPort.TenantSnapshot(
                100L, "P", "PERSONAL", TenantPlanTier.FREE, 0L, 10L, 1, 600, 1000000, 1, 1, 1);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(personal);
        assertEquals(BillingErrorCodeEnum.BILLING_SUBSCRIPTION_NOT_FOUND.code(),
                assertThrows(ClientException.class, () -> subSvc.getCurrentSubscription(actor)).getErrorCode());

        TenantAccessPort.TenantSnapshot team = new TenantAccessPort.TenantSnapshot(
                100L, "T", "TEAM", TenantPlanTier.STANDARD, 1L, 10L, 1, 600, 1000000, 1, 1, 1);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(team);
        when(subMapper.selectActiveByTenant(100L)).thenReturn(null);
        when(subMapper.selectLatestVisibleByTenant(100L)).thenReturn(null);
        BillingSubscriptionCurrentRespDTO emptyCur = subSvc.getCurrentSubscription(actor);
        assertFalse(emptyCur.getHasSubscription());

        // cancelSubscription：空请求 / 防抖命中 / Redis 降级 + clearGrace 与 remoteUnbind 异常隔离
        assertEquals(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(),
                assertThrows(ClientException.class, () -> subSvc.cancelSubscription(actor, null)).getErrorCode());
        BillingSubscriptionCancelReqDTO cancelReq = new BillingSubscriptionCancelReqDTO();
        cancelReq.setSubscriptionNo("SUB_X");
        when(vOps.setIfAbsent(anyString(), eq("1"), any())).thenReturn(false);
        assertEquals(BillingErrorCodeEnum.BILLING_RATE_LIMITED.code(),
                assertThrows(ClientException.class, () -> subSvc.cancelSubscription(actor, cancelReq)).getErrorCode());

        when(vOps.setIfAbsent(anyString(), eq("1"), any())).thenThrow(new RuntimeException("redis down"));
        BillingSubscriptionDO canceledSub = new BillingSubscriptionDO();
        canceledSub.setSubscriptionNo("SUB_X");
        canceledSub.setStatus(BillingSubscriptionStatus.CANCELED_AT_PERIOD_END.name());
        canceledSub.setProvider("STRIPE");
        canceledSub.setRecurringAmountMinor(0L);
        canceledSub.setSubscriberUserId(null);
        when(subTx.cancelByPlatformAdminTx(100L, "SUB_X"))
                .thenReturn(new BillingSubscriptionTxService.CancelResult(canceledSub, true, true, true));
        doThrow(new RuntimeException("grace")).when(fulfillPort).updatePlanGraceUntil(100L, null);
        doThrow(new RuntimeException("unbind")).when(unbindExec).executeUnbindBySubscriptionNo("SUB_X");
        BillingSubscriptionCurrentRespDTO afterCancel = subSvc.cancelSubscription(actor, cancelReq);
        assertEquals("0.00", afterCancel.getRecurringDisplayAmount());
        assertNull(afterCancel.getSubscriberDisplayName());

        // createPortalSession：无订阅 / 非允许状态 / 网关不支持 / 限流与降级
        assertEquals(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED.code(),
                assertThrows(ClientException.class, () -> subSvc.createPortalSession(actor)).getErrorCode());

        BillingSubscriptionDO expiredStripe = new BillingSubscriptionDO();
        expiredStripe.setSubscriptionNo("SUB_EX");
        expiredStripe.setProvider("STRIPE");
        expiredStripe.setProviderCustomerId("cus_1");
        expiredStripe.setStatus(BillingSubscriptionStatus.EXPIRED.name());
        expiredStripe.setSubscriberUserId(10L);
        when(subMapper.selectActiveByTenant(100L)).thenReturn(expiredStripe);
        assertEquals(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED.code(),
                assertThrows(ClientException.class, () -> subSvc.createPortalSession(actor)).getErrorCode());

        expiredStripe.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        when(vOps.increment(anyString())).thenReturn(999L);
        assertEquals(BillingErrorCodeEnum.BILLING_RATE_LIMITED.code(),
                assertThrows(ClientException.class, () -> subSvc.createPortalSession(actor)).getErrorCode());

        when(vOps.increment(anyString())).thenThrow(new RuntimeException("redis down"));
        when(stripeGw.supportsCustomerPortal()).thenReturn(false);
        assertEquals(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED.code(),
                assertThrows(ClientException.class, () -> subSvc.createPortalSession(actor)).getErrorCode());

        // 3. BillingSyncService 自动续费联动（首单关闭解约 + 支付宝周期单确认失败 + settlePaidFromQuery 解约）
        BillingSubscriptionRenewalExecutor renewalExec = mock(BillingSubscriptionRenewalExecutor.class);
        BillingSyncService syncSvc = new BillingSyncService(
                orderMapper, mock(BillingRefundMapper.class), orderTx, coord, refundCoord, registry,
                props, tenantAccess, redis, new SimpleMeterRegistry(), subTx, renewalExec, unbindExec);
        BillingOrderDO initCloseOrder = new BillingOrderDO();
        initCloseOrder.setOrderNo("BO_IC");
        initCloseOrder.setTenantId(100L);
        initCloseOrder.setProvider("STRIPE");
        initCloseOrder.setOrderSource("AUTO_RENEW_INITIAL");
        initCloseOrder.setSubscriptionNo("SUB_IC");
        initCloseOrder.setStatus("PENDING");
        initCloseOrder.setExpiresAt(LocalDateTime.now().minusMinutes(5));
        initCloseOrder.setVersion(1L);
        when(registry.findSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(stripeGw);
        when(stripeGw.queryOrder("BO_IC", null, null)).thenReturn(new GatewayOrderQueryResult(
                GatewayPaymentState.CLOSED, null, null, null, null, "expired"));
        when(orderTx.markClosedWithResultTx("BO_IC", BillingOrderStatus.PENDING, 1L,
                BillingOrderStatus.EXPIRED, "ORDER_EXPIRED", null))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(initCloseOrder, true));
        when(subTx.markSignFailedIfPendingTx("SUB_IC", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED))
                .thenReturn(List.of("SUB_IC"));
        syncSvc.compensateOrder(initCloseOrder);
        verify(unbindExec).executeUnbindAll(List.of("SUB_IC"));

        BillingOrderDO aliCycClose = new BillingOrderDO();
        aliCycClose.setOrderNo("BO_AC2");
        aliCycClose.setTenantId(100L);
        aliCycClose.setProvider("ALIPAY");
        aliCycClose.setOrderSource("AUTO_RENEW_CYCLE");
        aliCycClose.setSubscriptionNo("SUB_AC2");
        aliCycClose.setStatus("INIT");
        aliCycClose.setVersion(1L);
        RecurringPaymentGateway aliGw = mock(RecurringPaymentGateway.class);
        when(registry.findSettlementGateway(PaymentProviderType.ALIPAY)).thenReturn(aliGw);
        when(aliGw.queryOrder("BO_AC2", null, null)).thenReturn(new GatewayOrderQueryResult(
                GatewayPaymentState.NOT_FOUND, null, null, null, null, "ACQ.TRADE_NOT_EXIST"));
        when(orderTx.markClosedWithResultTx("BO_AC2", BillingOrderStatus.INIT, 1L,
                BillingOrderStatus.FAILED, "INIT_NOT_FOUND_ON_PROVIDER", null))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(aliCycClose, true));
        syncSvc.compensateOrder(aliCycClose);
        verify(renewalExec).onAlipayCycleFailureConfirmed("SUB_AC2", "INIT_NOT_FOUND_ON_PROVIDER", "支付宝周期扣款确认失败");

        when(aliGw.queryOrder("BO_AC2", null, null)).thenReturn(new GatewayOrderQueryResult(
                GatewayPaymentState.PAID, "tr_x", 29900L, "CNY", LocalDateTime.now(), "TRADE_SUCCESS"));
        when(orderTx.applySyncPaidTx(eq("BO_AC2"), eq(PaymentProviderType.ALIPAY), any()))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED,
                        aliCycClose, 55L, "LATE", "SUB_AC2"));
        syncSvc.compensateOrder(aliCycClose);
        verify(unbindExec).executeUnbindBySubscriptionNo("SUB_AC2");
        verify(refundCoord).executeRefundIfEnabled(55L);

        // 4. BillingRemoteUnbindExecutor 剩余边界（空列表、空串、null result、AT_PERIOD_END 模式、运行时异常、低重试告警）
        BillingRemoteUnbindExecutor realUnbind = new BillingRemoteUnbindExecutor(
                subMapper, registry, subTx, new SimpleMeterRegistry());
        realUnbind.executeUnbindAll(null);
        realUnbind.executeUnbindAll(List.of());
        realUnbind.executeUnbindAll(Arrays.asList(null, " "));
        realUnbind.executeUnbindBySubscriptionNo(" ");
        realUnbind.executeUnbind(null);

        BillingSubscriptionDO uSub = new BillingSubscriptionDO();
        uSub.setSubscriptionNo("SUB_U_EDGE");
        uSub.setProvider("STRIPE");
        uSub.setPendingRemoteUnbind(1);
        uSub.setRemoteUnbindMode(BillingRemoteUnbindMode.AT_PERIOD_END.name());
        uSub.setRemoteUnbindRetryCount(null);
        uSub.setVersion(1L);
        when(stripeGw.unbindSubscription(any())).thenReturn(null);
        when(subTx.scheduleRemoteUnbindRetryTx("SUB_U_EDGE", 1L, 0)).thenReturn(1);
        realUnbind.executeUnbind(uSub);
        doThrow(new RuntimeException("net err")).when(stripeGw).unbindSubscription(any());
        realUnbind.executeUnbind(uSub);
        org.mockito.Mockito.doReturn(GatewayUnbindResult.confirmed()).when(stripeGw).unbindSubscription(any());
        realUnbind.executeUnbind(uSub);
        verify(subTx).markRemoteUnboundTx("SUB_U_EDGE", 1L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void fulfillmentCoordinatorCoversTxTemplateEnrichmentAlipayAnchorsAndConflictCleanup() {
        TenantPlanFulfillmentPort fulfillPort = mock(TenantPlanFulfillmentPort.class);
        BillingOrderTxService orderTx = mock(BillingOrderTxService.class);
        BillingRefundCoordinator refundCoord = mock(BillingRefundCoordinator.class);
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingSubscriptionTxService subTx = mock(BillingSubscriptionTxService.class);
        BillingRemoteUnbindExecutor unbindExec = mock(BillingRemoteUnbindExecutor.class);
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingGatewayRegistry registry = mock(BillingGatewayRegistry.class);
        RecurringPaymentGateway stripeGw = mock(RecurringPaymentGateway.class);

        PlatformTransactionManager txMgr = mock(PlatformTransactionManager.class);
        when(txMgr.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ObjectProvider<BillingGatewayRegistry> regProvider = mock(ObjectProvider.class);
        when(regProvider.getIfAvailable()).thenReturn(registry);
        ObjectProvider<PlatformTransactionManager> txProvider = mock(ObjectProvider.class);
        when(txProvider.getIfAvailable()).thenReturn(txMgr);

        BillingFulfillmentCoordinator coord = new BillingFulfillmentCoordinator(
                fulfillPort, orderTx, refundCoord, orderMapper, subMapper, subTx,
                unbindExec, regProvider, txProvider);

        // 1. Stripe 首单补全上下文：先读本地 sub，再调 gateway.queryOrder 补齐 periodStart/End；捕获 queryOrder 异常
        BillingOrderDO stripeInit = new BillingOrderDO();
        stripeInit.setOrderNo("BO_SI_1");
        stripeInit.setTenantId(100L);
        stripeInit.setOperatorId(10L);
        stripeInit.setOrderType("UPGRADE");
        stripeInit.setTargetPlanTier("STANDARD");
        stripeInit.setBillingCycle("MONTHLY");
        stripeInit.setProvider("STRIPE");
        stripeInit.setOrderSource("AUTO_RENEW_INITIAL");
        stripeInit.setSubscriptionNo("SUB_SI_1");
        stripeInit.setProviderSessionId("cs_si_1");
        stripeInit.setStatus("PAID");
        stripeInit.setVersion(1L);

        BillingSubscriptionDO localSub = new BillingSubscriptionDO();
        localSub.setSubscriptionNo("SUB_SI_1");
        localSub.setProviderSubscriptionId("sub_loc");
        localSub.setProviderCustomerId("cus_loc");
        localSub.setVersion(2L);
        when(subMapper.selectBySubscriptionNo("SUB_SI_1")).thenReturn(localSub);
        when(registry.findRecurringSettlementGateway(PaymentProviderType.STRIPE)).thenReturn(stripeGw);

        LocalDateTime pStart = LocalDateTime.of(2026, 5, 1, 0, 0);
        LocalDateTime pEnd = LocalDateTime.of(2026, 6, 1, 0, 0);
        when(stripeGw.queryOrder("BO_SI_1", "cs_si_1", null)).thenReturn(new GatewayOrderQueryResult(
                GatewayPaymentState.PAID, "pi_1", 26312L, "USD", pStart, "paid",
                "sub_q", "cus_q", "in_q", pStart, pEnd));
        TenantPlanFulfillmentResult okRes = TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.FREE, TenantPlanTier.STANDARD, 2L, pEnd);
        when(fulfillPort.fulfillPaidOrder(any())).thenReturn(okRes);
        when(orderTx.markFulfilledTx("BO_SI_1", 1L, null)).thenReturn(stripeInit);
        when(subTx.onOrderFulfilledTx(eq(stripeInit), eq(okRes), eq("sub_loc"), eq("cus_loc"), eq(pStart), eq(pEnd)))
                .thenReturn(List.of("SUB_OLD_1"));

        coord.fulfillPaidOrder(stripeInit, null);
        verify(unbindExec).executeUnbindAll(List.of("SUB_OLD_1"));

        // 周期单通过 queryInvoice 补全周期；queryInvoice 抛异常也能降级继续完成履约
        BillingOrderDO stripeCycle = new BillingOrderDO();
        stripeCycle.setOrderNo("BO_SC_1");
        stripeCycle.setTenantId(100L);
        stripeCycle.setOperatorId(10L);
        stripeCycle.setOrderType("RENEW");
        stripeCycle.setTargetPlanTier("STANDARD");
        stripeCycle.setBillingCycle("MONTHLY");
        stripeCycle.setProvider("STRIPE");
        stripeCycle.setOrderSource("AUTO_RENEW_CYCLE");
        stripeCycle.setSubscriptionNo("SUB_SC_1");
        stripeCycle.setProviderInvoiceId("in_sc_1");
        stripeCycle.setStatus("PAID");
        stripeCycle.setVersion(1L);

        when(subMapper.selectBySubscriptionNo("SUB_SC_1")).thenReturn(null);
        when(stripeGw.queryInvoice("in_sc_1")).thenReturn(
                new GatewayInvoiceQueryResult(GatewayInvoiceQueryResult.InvoiceState.PAID,
                        "in_sc_1", "pi_sc", 29900L, "USD", pStart, pStart, pEnd, "paid"));
        when(orderTx.markFulfilledTx("BO_SC_1", 1L, null)).thenReturn(null);
        when(subTx.onOrderFulfilledTx(eq(stripeCycle), any(), any(), any(), eq(pStart), eq(pEnd))).thenReturn(null);
        coord.fulfillPaidOrder(stripeCycle, null);

        doThrow(new RuntimeException("stripe timeout")).when(stripeGw).queryInvoice("in_sc_1");
        coord.fulfillPaidOrder(stripeCycle, null);

        // 2. 支付宝首单（无 sub 行、有/无 order.createTime）及周期单（无 nextBillingAt、过去周期推进到未来）权威到期计算
        BillingOrderDO aliInit = new BillingOrderDO();
        aliInit.setOrderNo("BO_AI_1");
        aliInit.setTenantId(100L);
        aliInit.setOperatorId(10L);
        aliInit.setOrderType("UPGRADE");
        aliInit.setTargetPlanTier("STANDARD");
        aliInit.setBillingCycle("MONTHLY");
        aliInit.setProvider("ALIPAY");
        aliInit.setOrderSource("AUTO_RENEW_INITIAL");
        aliInit.setSubscriptionNo("SUB_AI_MISS");
        aliInit.setCreateTime(LocalDateTime.of(2026, 3, 10, 12, 0));
        aliInit.setStatus("PAID");
        aliInit.setVersion(1L);
        when(subMapper.selectBySubscriptionNo("SUB_AI_MISS")).thenReturn(null);
        when(orderTx.markFulfilledTx("BO_AI_1", 1L, null)).thenReturn(aliInit);
        when(subTx.onOrderFulfilledTx(eq(aliInit), any(), any(), any(), any(), any())).thenReturn(List.of());
        coord.fulfillPaidOrder(aliInit, null);

        aliInit.setCreateTime(null);
        coord.fulfillPaidOrder(aliInit, null);

        BillingOrderDO aliCycle = new BillingOrderDO();
        aliCycle.setOrderNo("BO_AC_1");
        aliCycle.setTenantId(100L);
        aliCycle.setOperatorId(10L);
        aliCycle.setOrderType("RENEW");
        aliCycle.setTargetPlanTier("STANDARD");
        aliCycle.setBillingCycle("MONTHLY");
        aliCycle.setProvider("ALIPAY");
        aliCycle.setOrderSource("AUTO_RENEW_CYCLE");
        aliCycle.setSubscriptionNo("SUB_AC_OLD");
        aliCycle.setStatus("PAID");
        aliCycle.setVersion(1L);
        BillingSubscriptionDO aliSubOld = new BillingSubscriptionDO();
        aliSubOld.setSubscriptionNo("SUB_AC_OLD");
        aliSubOld.setNextBillingAt(null);
        aliSubOld.setCurrentPeriodEnd(LocalDateTime.of(2020, 1, 10, 10, 0));
        aliSubOld.setBillingAnchorDay(null);
        when(subMapper.selectBySubscriptionNo("SUB_AC_OLD")).thenReturn(aliSubOld);
        when(orderTx.markFulfilledTx("BO_AC_1", 1L, null)).thenReturn(aliCycle);
        when(subTx.onOrderFulfilledTx(eq(aliCycle), any(), any(), any(), any(), any())).thenReturn(List.of());
        coord.fulfillPaidOrder(aliCycle, null);

        // 非 STRIPE/ALIPAY 提供商回退 ctx.periodEnd()
        aliCycle.setProvider("PAYPAL");
        coord.fulfillPaidOrder(aliCycle, null,
                new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(null, null, pStart, pEnd));

        // 3. 永久履约冲突：首单绑定协议并触发解绑 + 周期单触发 terminateCycleOnPermanentConflictTx 并解绑
        TenantPlanFulfillmentResult conflictRes = TenantPlanFulfillmentResult.permanentConflict(
                TenantPlanTier.FREE, "TENANT_INACTIVE");
        when(fulfillPort.fulfillPaidOrder(any())).thenReturn(conflictRes);
        when(orderTx.markRefundAfterFulfillConflictTx(anyString(), any(), anyString(), any()))
                .thenReturn(new BillingOrderTxService.FulfillConflictTxResult(stripeInit, 99L));
        when(subTx.markSignFailedIfPendingTx("SUB_SI_1", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED))
                .thenReturn(List.of("SUB_SI_1"));
        coord.fulfillPaidOrder(stripeInit, null,
                new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext("sub_bind", "cus_bind", null, null));
        verify(subMapper).casBindProviderAgreement("SUB_SI_1", 2L, "sub_bind", "cus_bind");
        verify(unbindExec).executeUnbindAll(List.of("SUB_SI_1"));

        when(subTx.terminateCycleOnPermanentConflictTx(
                "SUB_SC_1", BillingSubscriptionCancelSource.PLAN_EXPIRED_DOWNGRADED))
                .thenReturn(List.of("SUB_SC_1"));
        coord.fulfillPaidOrder(stripeCycle, null);
        verify(unbindExec).executeUnbindAll(List.of("SUB_SC_1"));
    }

    @Test
    void webhookServiceCoversUnbindSideEffectsAlipayCycleClosedAndSyncErrorIsolation() {
        BillingGatewayRegistry registry = mock(BillingGatewayRegistry.class);
        BillingOrderTxService orderTx = mock(BillingOrderTxService.class);
        BillingFulfillmentCoordinator fulfillCoord = mock(BillingFulfillmentCoordinator.class);
        BillingRefundCoordinator refundCoord = mock(BillingRefundCoordinator.class);
        BillingSubscriptionTxService subTx = mock(BillingSubscriptionTxService.class);
        BillingSubscriptionRenewalExecutor renewalExec = mock(BillingSubscriptionRenewalExecutor.class);
        BillingSubscriptionNoticeService noticeSvc = mock(BillingSubscriptionNoticeService.class);
        BillingRemoteUnbindExecutor unbindExec = mock(BillingRemoteUnbindExecutor.class);
        TenantPlanFulfillmentPort fulfillPort = mock(TenantPlanFulfillmentPort.class);

        BillingWebhookService webhookSvc = new BillingWebhookService(
                registry, orderTx, fulfillCoord, refundCoord, new SimpleMeterRegistry(),
                subTx, renewalExec, noticeSvc, unbindExec, fulfillPort);

        PaymentGateway aliGw = mock(PaymentGateway.class);
        when(registry.findSettlementGateway(PaymentProviderType.ALIPAY)).thenReturn(aliGw);
        when(aliGw.ackSuccess()).thenReturn(new GatewayWebhookAck(200, "text/plain", "success"));

        GatewayWebhookRequest req = new GatewayWebhookRequest(
                "alipay", "body".getBytes(StandardCharsets.UTF_8), "application/json", "UTF-8", Map.of());

        // 1. COMPLETED_NO_FULFILL + unbindSubscriptionNo + 支付宝周期单 TRADE_CLOSED 触发 onAlipayCycleFailureConfirmed
        BillingOrderDO aliCycOrder = new BillingOrderDO();
        aliCycOrder.setOrderNo("BO_AC_W");
        aliCycOrder.setOrderSource("AUTO_RENEW_CYCLE");
        aliCycOrder.setSubscriptionNo("SUB_AC_W");
        GatewayWebhookEvent closedEv = new GatewayWebhookEvent(
                "ev_1", "TRADE_CLOSED", GatewayWebhookAction.CLOSED, "BO_AC_W", "tr_1",
                null, null, null, null, "{}", null);
        when(aliGw.parseAndVerifyWebhook(req)).thenReturn(closedEv);
        when(orderTx.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(closedEv), anyString()))
                .thenReturn(new BillingOrderTxService.WebhookTxResult(
                        BillingOrderTxService.WebhookTxOutcome.COMPLETED_NO_FULFILL,
                        1L, aliCycOrder, null, null, "SUB_AC_W", true));
        webhookSvc.handleWebhook(req);
        verify(unbindExec).executeUnbindBySubscriptionNo("SUB_AC_W");
        verify(renewalExec).onAlipayCycleFailureConfirmed("SUB_AC_W", "TRADE_CLOSED", "支付宝周期扣款交易关闭");

        // 2. REFUND_REQUIRED 携带 unbindSubscriptionNo 与 refundId
        when(orderTx.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(closedEv), anyString()))
                .thenReturn(new BillingOrderTxService.WebhookTxResult(
                        BillingOrderTxService.WebhookTxOutcome.REFUND_REQUIRED,
                        2L, aliCycOrder, 88L, "LATE", "SUB_REF_U", false));
        webhookSvc.handleWebhook(req);
        verify(unbindExec).executeUnbindBySubscriptionNo("SUB_REF_U");
        verify(refundCoord).executeRefundIfEnabled(88L);

        // 3. READY_FOR_FULFILLMENT 透传非空 subscriptionData -> toFulfillmentContext
        LocalDateTime ps = LocalDateTime.of(2026, 5, 1, 0, 0);
        LocalDateTime pe = LocalDateTime.of(2026, 6, 1, 0, 0);
        GatewaySubscriptionWebhookData subData = new GatewaySubscriptionWebhookData(
                "SUB_RD", "sub_rd", "cus_rd", "in_rd", "subscription_create",
                ps, pe, false, "active", null, null);
        GatewayWebhookEvent paidEv = new GatewayWebhookEvent(
                "ev_2", "checkout.session.completed", GatewayWebhookAction.PAID,
                "BO_RD", "pi_rd", "cs_rd", 26312L, "USD", ps, "{}", subData);
        when(aliGw.parseAndVerifyWebhook(req)).thenReturn(paidEv);
        when(orderTx.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(paidEv), anyString()))
                .thenReturn(new BillingOrderTxService.WebhookTxResult(
                        BillingOrderTxService.WebhookTxOutcome.READY_FOR_FULFILLMENT,
                        3L, aliCycOrder, null, null, null, false));
        webhookSvc.handleWebhook(req);
        verify(fulfillCoord).fulfillPaidOrder(eq(aliCycOrder), eq(3L),
                eq(new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext("sub_rd", "cus_rd", ps, pe)));

        // 4. SUBSCRIPTION_DELETED：sync==null 及 UNBOUND_BY_PROVIDER 清宽限与站内信抛异常均安全隔离
        GatewayWebhookEvent delEv = new GatewayWebhookEvent(
                "ev_3", "customer.subscription.deleted", GatewayWebhookAction.SUBSCRIPTION_DELETED,
                null, null, null, null, null, null, "{}", subData);
        when(aliGw.parseAndVerifyWebhook(req)).thenReturn(delEv);
        when(orderTx.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(delEv), anyString()))
                .thenReturn(new BillingOrderTxService.WebhookTxResult(
                        BillingOrderTxService.WebhookTxOutcome.SUBSCRIPTION_EVENT,
                        4L, null, null, null, null, false));
        when(subTx.handleProviderSubscriptionSyncTx(PaymentProviderType.ALIPAY, "SUB_RD", "sub_rd",
                true, true, Boolean.FALSE)).thenReturn(null);
        webhookSvc.handleWebhook(req);

        BillingSubscriptionDO unboundSub = new BillingSubscriptionDO();
        unboundSub.setSubscriptionNo("SUB_RD");
        unboundSub.setTenantId(100L);
        when(subTx.handleProviderSubscriptionSyncTx(PaymentProviderType.ALIPAY, "SUB_RD", "sub_rd",
                true, true, Boolean.FALSE))
                .thenReturn(new BillingSubscriptionTxService.ProviderSyncResult(
                        BillingSubscriptionTxService.ProviderSyncResult.Outcome.UNBOUND_BY_PROVIDER,
                        unboundSub, true));
        doThrow(new RuntimeException("grace err")).when(fulfillPort).updatePlanGraceUntil(100L, null);
        doThrow(new RuntimeException("notice err")).when(noticeSvc)
                .dispatchSubscriptionUnboundNotice(unboundSub, BillingSubscriptionCancelSource.PROVIDER_USER, null);
        webhookSvc.handleWebhook(req);
        verify(fulfillPort).updatePlanGraceUntil(100L, null);
        verify(noticeSvc).dispatchSubscriptionUnboundNotice(
                unboundSub, BillingSubscriptionCancelSource.PROVIDER_USER, null);

        // 5. SUBSCRIPTION_EVENT 未知 action 落入 default 分支
        GatewayWebhookEvent otherSubEv = new GatewayWebhookEvent(
                "ev_4", "other", GatewayWebhookAction.IGNORED, null, null, null, null, null, null, "{}", subData);
        when(aliGw.parseAndVerifyWebhook(req)).thenReturn(otherSubEv);
        when(orderTx.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(otherSubEv), anyString()))
                .thenReturn(new BillingOrderTxService.WebhookTxResult(
                        BillingOrderTxService.WebhookTxOutcome.SUBSCRIPTION_EVENT,
                        5L, null, null, null, null, false));
        webhookSvc.handleWebhook(req);
        verify(orderTx).markWebhookEventProcessedTx(5L, null, "IGNORED");
    }
}
