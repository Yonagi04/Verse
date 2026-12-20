package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingCycle;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingWebhookEventDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingWebhookEventMapper;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderCreateReqDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderPageRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingProvidersRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;

class BillingOrderServiceAndTxTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private TenantAccessPort tenantAccess;
    private BillingOrderMapper orderMapper;
    private BillingWebhookEventMapper webhookEventMapper;
    private BillingRefundMapper refundMapper;
    private BillingProperties properties;
    private BillingOrderTxService txService;
    private PaymentGateway alipayGateway;
    private StringRedisTemplate redisTemplate;
    private RedissonClient redissonClient;
    private BillingOrderService orderService;

    @BeforeEach
    void setUp() {
        tenantAccess = mock(TenantAccessPort.class);
        orderMapper = mock(BillingOrderMapper.class);
        webhookEventMapper = mock(BillingWebhookEventMapper.class);
        refundMapper = mock(BillingRefundMapper.class);
        properties = new BillingProperties();
        properties.setEnabled(true);
        properties.setReturnBaseUrl("https://app.example.com");
        properties.setNotifyBaseUrl("https://api.example.com");
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        txService = new BillingOrderTxService(
                tenantAccess, orderMapper, webhookEventMapper, refundMapper, properties, meterRegistry);

        when(orderMapper.casMarkRefundState(anyString(), anyString(), anyLong(), anyString(),
                anyString(), any(), any(), any())).thenReturn(1);
        when(refundMapper.insert(any(BillingRefundDO.class))).thenAnswer(inv -> {
            BillingRefundDO r = inv.getArgument(0);
            if (r.getId() == null) {
                r.setId(500L);
            }
            return 1;
        });

        alipayGateway = mock(PaymentGateway.class);
        when(alipayGateway.provider()).thenReturn(PaymentProviderType.ALIPAY);
        when(alipayGateway.currency()).thenReturn(BillingCurrency.CNY);
        when(alipayGateway.checkoutType()).thenReturn(CheckoutType.REDIRECT_URL);
        when(alipayGateway.isCheckoutEnabled()).thenReturn(true);
        when(alipayGateway.isSettlementConfigured()).thenReturn(true);

        redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.increment(anyString())).thenReturn(1L);

        redissonClient = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        try {
            when(lock.tryLock(anyLong(), any())).thenReturn(true);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        BillingGatewayRegistry registry = new BillingGatewayRegistry(List.of(alipayGateway));
        orderService = new BillingOrderService(
                properties, registry, txService, orderMapper, refundMapper, tenantAccess,
                redisTemplate, redissonClient, meterRegistry);
    }

    @Test
    void txAChecksClientIdempotencyBeforeVersionAndMapsActiveTenantConflict() {
        UserContext actor = adminContext(1L, 100L);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(teamSnapshot(100L, TenantPlanTier.STANDARD, 5L));

        // 1. 已终态订单幂等重放不误报 PLAN_VERSION_CONFLICT（实时版本已变为 5，快照为 4）
        BillingOrderDO fulfilled = sampleOrder("BO_TERM", 100L, BillingOrderStatus.FULFILLED);
        fulfilled.setExpectedPlanVersion(4L);
        when(orderMapper.selectByTenantAndClientRequestId(100L, "req-term-1")).thenReturn(fulfilled);
        BillingOrderTxService.CreateInitResult replay = txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.STANDARD, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 4L, "req-term-1");
        assertFalse(replay.newlyCreated());
        assertEquals("BO_TERM", replay.order().getOrderNo());

        // 2. 相同幂等键参数不一致报 A002207
        ClientException conflict = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.PREMIUM, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 4L, "req-term-1"));
        assertEquals(BillingErrorCodeEnum.BILLING_IDEMPOTENCY_CONFLICT.code(), conflict.getErrorCode());

        // 3. uk_active_tenant 冲突转 A002202
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(teamSnapshot(100L, TenantPlanTier.FREE, 1L));
        when(orderMapper.selectByTenantAndClientRequestId(100L, "req-new-2")).thenReturn(null);
        when(orderMapper.insert(any(BillingOrderDO.class))).thenThrow(new DuplicateKeyException("uk_active_tenant"));
        when(orderMapper.selectActiveByTenant(100L))
                .thenReturn(sampleOrder("BO_ACT", 100L, BillingOrderStatus.PENDING));

        ClientException activeEx = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.STANDARD, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 1L, "req-new-2"));
        assertEquals(BillingErrorCodeEnum.BILLING_PENDING_ORDER_EXISTS.code(), activeEx.getErrorCode());
    }

    @Test
    void txARejectsPersonalTenantAndVersionConflict() {
        UserContext actor = adminContext(1L, 10L);
        TenantAccessPort.TenantSnapshot personal = new TenantAccessPort.TenantSnapshot(
                10L, "Me", "PERSONAL", TenantPlanTier.FREE, 0L, 1L, 1, null, null, 0, 0, 0);
        when(tenantAccess.requireContext(actor, 10L)).thenReturn(personal);

        ClientException personalEx = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 10L, BillingOrderType.UPGRADE, TenantPlanTier.STANDARD, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 0L, "req-personal-1"));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_PERSONAL_UPGRADE_FORBIDDEN.code(), personalEx.getErrorCode());

        when(tenantAccess.requireContext(actor, 10L)).thenReturn(teamSnapshot(10L, TenantPlanTier.FREE, 2L));
        when(orderMapper.selectByTenantAndClientRequestId(10L, "req-ver-1")).thenReturn(null);
        ClientException verEx = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 10L, BillingOrderType.UPGRADE, TenantPlanTier.STANDARD, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 1L, "req-ver-1"));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_VERSION_CONFLICT.code(), verEx.getErrorCode());
    }

    @Test
    void tx1HandlesRetryWithoutShortCircuitAndFlagsAmountMismatchLatePaidAndDuplicateTradeNo() {
        // 1. 重复事件在事件为 RECEIVED 且订单仍为 PAID 时继续进入履约（绝不短路重试）
        BillingWebhookEventDO receivedEvent = new BillingWebhookEventDO();
        receivedEvent.setId(99L);
        receivedEvent.setProcessStatus("RECEIVED");
        when(webhookEventMapper.insert(any(BillingWebhookEventDO.class)))
                .thenThrow(new DuplicateKeyException("uk_provider_event"));
        when(webhookEventMapper.selectByProviderAndEventId("ALIPAY", "evt-retry")).thenReturn(receivedEvent);
        BillingOrderDO paidOrder = sampleOrder("BO_PAID", 100L, BillingOrderStatus.PAID);
        paidOrder.setProviderTradeNo("TRADE_1");
        when(orderMapper.selectByOrderNo("BO_PAID")).thenReturn(paidOrder);

        GatewayWebhookEvent retryEvt = new GatewayWebhookEvent(
                "evt-retry", "TRADE_SUCCESS", GatewayWebhookAction.PAID,
                "BO_PAID", "BO_PAID", "TRADE_1", 29900L, "CNY", nowShanghai(), "{}");
        BillingOrderTxService.WebhookTxResult retryRes =
                txService.recordWebhookAndApplyTx(PaymentProviderType.ALIPAY, retryEvt, "digest");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.READY_FOR_FULFILLMENT, retryRes.outcome());

        // 2. 实付金额不符 -> REFUND_REQUIRED
        when(webhookEventMapper.insert(any(BillingWebhookEventDO.class))).thenAnswer(inv -> {
            BillingWebhookEventDO e = inv.getArgument(0);
            e.setId(100L);
            return 1;
        });
        BillingOrderDO pending = sampleOrder("BO_MISMATCH", 100L, BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNo("BO_MISMATCH")).thenReturn(pending);
        GatewayWebhookEvent mismatchEvt = new GatewayWebhookEvent(
                "evt-mismatch", "TRADE_SUCCESS", GatewayWebhookAction.PAID,
                "BO_MISMATCH", "BO_MISMATCH", "TRADE_M", 1L, "CNY", nowShanghai(), "{}");
        BillingOrderTxService.WebhookTxResult mismatchRes =
                txService.recordWebhookAndApplyTx(PaymentProviderType.ALIPAY, mismatchEvt, "digest");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.REFUND_REQUIRED, mismatchRes.outcome());
        assertEquals("AMOUNT_OR_CURRENCY_MISMATCH", mismatchRes.reason());

        // 3. 已取消订单迟到付款 -> REFUND_REQUIRED
        BillingOrderDO canceled = sampleOrder("BO_CANCELED", 100L, BillingOrderStatus.CANCELED);
        when(orderMapper.selectByOrderNo("BO_CANCELED")).thenReturn(canceled);
        GatewayWebhookEvent lateEvt = new GatewayWebhookEvent(
                "evt-late", "TRADE_SUCCESS", GatewayWebhookAction.PAID,
                "BO_CANCELED", "BO_CANCELED", "TRADE_LATE", 29900L, "CNY", nowShanghai(), "{}");
        BillingOrderTxService.WebhookTxResult lateRes =
                txService.recordWebhookAndApplyTx(PaymentProviderType.ALIPAY, lateEvt, "digest");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.REFUND_REQUIRED, lateRes.outcome());
        assertEquals("LATE_PAID_AFTER_CLOSED", lateRes.reason());

        // 4. 已履约同号重复 -> COMPLETED_NO_FULFILL 且事件标 PROCESSED；异号双付 -> REFUND_REQUIRED
        BillingOrderDO done = sampleOrder("BO_DONE", 100L, BillingOrderStatus.FULFILLED);
        done.setProviderTradeNo("TRADE_ORIG");
        when(orderMapper.selectByOrderNo("BO_DONE")).thenReturn(done);

        GatewayWebhookEvent sameTrade = new GatewayWebhookEvent(
                "evt-same", "TRADE_SUCCESS", GatewayWebhookAction.PAID,
                "BO_DONE", "BO_DONE", "TRADE_ORIG", 29900L, "CNY", nowShanghai(), "{}");
        BillingOrderTxService.WebhookTxResult sameRes =
                txService.recordWebhookAndApplyTx(PaymentProviderType.ALIPAY, sameTrade, "digest");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.COMPLETED_NO_FULFILL, sameRes.outcome());

        GatewayWebhookEvent diffTrade = new GatewayWebhookEvent(
                "evt-diff", "TRADE_SUCCESS", GatewayWebhookAction.PAID,
                "BO_DONE", "BO_DONE", "TRADE_SECOND", 29900L, "CNY", nowShanghai(), "{}");
        BillingOrderTxService.WebhookTxResult diffRes =
                txService.recordWebhookAndApplyTx(PaymentProviderType.ALIPAY, diffTrade, "digest");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.REFUND_REQUIRED, diffRes.outcome());
        assertEquals("DUPLICATE_PROVIDER_TRADE_NO", diffRes.reason());
    }

    @Test
    void createOrderOrchestratesTwoPhaseAndMarksFailedOnlyOnDefiniteRejection() {
        UserContext actor = adminContext(1L, 100L);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(teamSnapshot(100L, TenantPlanTier.FREE, 0L));
        when(orderMapper.selectByTenantAndClientRequestId(eq(100L), anyString())).thenReturn(null);
        when(orderMapper.insert(any(BillingOrderDO.class))).thenReturn(1);

        // 1. 正常两阶段创单
        when(alipayGateway.createCheckout(any())).thenReturn(new GatewayCheckoutResult(
                "S1", CheckoutType.REDIRECT_URL, "https://openapi-sandbox.dl.alipaydev.com/gateway.do?x=1"));
        BillingOrderDO pendingSnapshot = sampleOrder("BO_OK", 100L, BillingOrderStatus.PENDING);
        pendingSnapshot.setCheckoutType("REDIRECT_URL");
        pendingSnapshot.setCheckoutPayload("https://openapi-sandbox.dl.alipaydev.com/gateway.do?x=1");
        when(orderMapper.selectByOrderNo(anyString())).thenReturn(pendingSnapshot);

        BillingOrderCreateReqDTO req = createReq("client-req-0001");
        BillingOrderDetailRespDTO resp = orderService.createOrder(actor, req);
        assertEquals("PENDING", resp.getStatus());
        assertNotNull(resp.getCheckoutPayload());
        verify(orderMapper).casMarkPending(anyString(), eq(0L), eq("S1"), eq("REDIRECT_URL"), anyString(), any());

        // 2. 确定业务拒单（ClientException）释放 INIT 为 FAILED
        when(alipayGateway.createCheckout(any()))
                .thenThrow(new ClientException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR));
        assertThrows(ClientException.class, () -> orderService.createOrder(actor, createReq("client-req-0002")));
        verify(orderMapper).casMarkClosed(
                anyString(), eq("INIT"), eq(0L), eq("FAILED"), anyString(), any(), isNull());

        // 3. 超时未知异常（ServerException）保留 INIT 待补偿，不立刻标 FAILED
        BillingOrderMapper freshMapper = mock(BillingOrderMapper.class);
        when(freshMapper.insert(any(BillingOrderDO.class))).thenReturn(1);
        BillingOrderTxService freshTx = new BillingOrderTxService(
                tenantAccess, freshMapper, webhookEventMapper, refundMapper, properties, new SimpleMeterRegistry());
        BillingOrderService freshService = new BillingOrderService(
                properties, new BillingGatewayRegistry(List.of(alipayGateway)), freshTx, freshMapper,
                refundMapper, tenantAccess, redisTemplate, redissonClient, new SimpleMeterRegistry());
        doThrow(new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR))
                .when(alipayGateway).createCheckout(any());
        assertThrows(ServerException.class, () -> freshService.createOrder(actor, createReq("client-req-0003")));
        verify(freshMapper, never())
                .casMarkClosed(anyString(), anyString(), anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void listProvidersAndReadOnlyDetailEnforceTenantIsolation() {
        BillingProvidersRespDTO providers = orderService.listProviders();
        assertTrue(providers.getEnabled());
        assertEquals(1, providers.getProviders().size());
        assertEquals("CNY", providers.getPricingCatalog().get(0).getCurrency());

        UserContext actor = adminContext(1L, 100L);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(teamSnapshot(100L, TenantPlanTier.FREE, 0L));
        when(orderMapper.selectByOrderNoAndTenant("BO_OTHER", 100L)).thenReturn(null);
        ClientException notFound = assertThrows(ClientException.class,
                () -> orderService.getOrderDetail(actor, "BO_OTHER"));
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND.code(), notFound.getErrorCode());

        // TX3 并发 CAS 返 0 时若订单已 FULFILLED 仍收口回调事件
        BillingOrderDO alreadyFulfilled = sampleOrder("BO_RACE", 100L, BillingOrderStatus.FULFILLED);
        when(orderMapper.casMarkFulfilled(eq("BO_RACE"), eq(1L), any())).thenReturn(0);
        when(orderMapper.selectByOrderNo("BO_RACE")).thenReturn(alreadyFulfilled);
        txService.markFulfilledTx("BO_RACE", 1L, 77L);
        verify(webhookEventMapper).updateProcessStatus(eq(77L), eq("PROCESSED"), eq("BO_RACE"), isNull(), any());
    }

    @Test
    void createOrderHandlesDisabledInvalidParamsRateLimitLockAndIdempotentReplay() throws Exception {
        UserContext actor = adminContext(1L, 100L);

        // 1. 总开关关闭返 A002200
        properties.setEnabled(false);
        ClientException disabledEx = assertThrows(ClientException.class,
                () -> orderService.createOrder(actor, createReq("req-disabled")));
        assertEquals(BillingErrorCodeEnum.BILLING_DISABLED.code(), disabledEx.getErrorCode());
        assertFalse(orderService.listProviders().getEnabled());
        properties.setEnabled(true);

        // 2. 非法参数（FREE 目标方案 / 非法版本号 / 缺失 actor）
        BillingOrderCreateReqDTO badReq = createReq("req-bad");
        badReq.setTargetPlan("FREE");
        ClientException badPlan = assertThrows(ClientException.class, () -> orderService.createOrder(actor, badReq));
        assertEquals(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(), badPlan.getErrorCode());

        badReq.setTargetPlan("STANDARD");
        badReq.setExpectedPlanVersion("-1");
        assertThrows(ClientException.class, () -> orderService.createOrder(actor, badReq));
        assertThrows(ClientException.class, () -> orderService.createOrder(null, createReq("req-no-actor")));

        // 3. 创单限频触发 A002208
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = redisTemplate.opsForValue();
        when(valueOps.increment(anyString())).thenReturn(99L);
        ClientException limited = assertThrows(ClientException.class,
                () -> orderService.createOrder(actor, createReq("req-rate")));
        assertEquals(BillingErrorCodeEnum.BILLING_RATE_LIMITED.code(), limited.getErrorCode());

        // 4. Redis 故障降级后继续走锁；锁竞争失败返 A002202
        when(valueOps.increment(anyString())).thenThrow(new RuntimeException("redis down"));
        RLock lock = redissonClient.getLock("any");
        when(lock.tryLock(anyLong(), any())).thenReturn(false);
        ClientException lockBusy = assertThrows(ClientException.class,
                () -> orderService.createOrder(actor, createReq("req-lock")));
        assertEquals(BillingErrorCodeEnum.BILLING_PENDING_ORDER_EXISTS.code(), lockBusy.getErrorCode());

        // 5. 客户端幂等重放不重复调用上游 createCheckout
        when(lock.tryLock(anyLong(), any())).thenReturn(true);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(teamSnapshot(100L, TenantPlanTier.FREE, 0L));
        BillingOrderDO existing = sampleOrder("BO_REPLAY", 100L, BillingOrderStatus.PENDING);
        existing.setCheckoutType("REDIRECT_URL");
        existing.setCheckoutPayload("https://pay.example.com/1");
        when(orderMapper.selectByTenantAndClientRequestId(100L, "req-replay")).thenReturn(existing);
        BillingOrderDetailRespDTO replayed = orderService.createOrder(actor, createReq("req-replay"));
        assertEquals("BO_REPLAY", replayed.getOrderNo());
        assertEquals("https://pay.example.com/1", replayed.getCheckoutPayload());
        verify(alipayGateway, never()).createCheckout(any());

        // 6. 解锁阶段 Redis 异常绝不覆盖主流程返回，且不额外远程调用 isHeldByCurrentThread；tryLock 异常平滑降级直走 DB
        doThrow(new RuntimeException("redis unlock glitch")).when(lock).unlock();
        BillingOrderDetailRespDTO replayedDespiteUnlockFail =
                orderService.createOrder(actor, createReq("req-replay"));
        assertEquals("BO_REPLAY", replayedDespiteUnlockFail.getOrderNo());
        verify(lock, never()).isHeldByCurrentThread();

        RLock degradedLock = mock(RLock.class);
        when(redissonClient.getLock(anyString())).thenReturn(degradedLock);
        when(degradedLock.tryLock(anyLong(), any())).thenThrow(new RuntimeException("redis down"));
        BillingOrderDetailRespDTO degradedReplay = orderService.createOrder(actor, createReq("req-replay"));
        assertEquals("BO_REPLAY", degradedReplay.getOrderNo());
        verify(degradedLock, never()).unlock();
    }

    @Test
    void listOrdersAndGetOrderDetailEnforcePaginationBoundsAndHidePayloadInList() {
        UserContext actor = adminContext(1L, 100L);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(teamSnapshot(100L, TenantPlanTier.STANDARD, 2L));

        // 空列表与分页越界
        when(orderMapper.countByTenant(100L)).thenReturn(0L);
        BillingOrderPageRespDTO empty = orderService.listOrders(actor, 0, 100);
        assertEquals(1, empty.getPage());
        assertEquals(50, empty.getSize());
        assertTrue(empty.getItems().isEmpty());

        when(orderMapper.countByTenant(100L)).thenReturn(2L);
        BillingOrderPageRespDTO outOfRange = orderService.listOrders(actor, 5, 10);
        assertTrue(outOfRange.getItems().isEmpty());

        // Nit 1：超大页码按 long 判定越界，严禁 int 溢出绕过短路返回第 1 页
        BillingOrderPageRespDTO overflowPage = orderService.listOrders(actor, 100_000_000, 50);
        assertTrue(overflowPage.getItems().isEmpty());
        verify(orderMapper, never()).selectPageByTenant(eq(100L), anyInt(), eq(50));

        // 列表接口隐藏 checkoutPayload，详情接口在未过期 PENDING 时返回 checkoutPayload
        BillingOrderDO pending = sampleOrder("BO_LIST_1", 100L, BillingOrderStatus.PENDING);
        pending.setCheckoutType("REDIRECT_URL");
        pending.setCheckoutPayload("https://pay.example.com/session");
        when(orderMapper.selectPageByTenant(100L, 0, 20)).thenReturn(List.of(pending));
        BillingOrderPageRespDTO page = orderService.listOrders(actor, null, null);
        assertEquals(1, page.getItems().size());
        assertNull(page.getItems().get(0).getCheckoutPayload());

        when(orderMapper.selectByOrderNoAndTenant("BO_LIST_1", 100L)).thenReturn(pending);
        BillingOrderDetailRespDTO detail = orderService.getOrderDetail(actor, "BO_LIST_1");
        assertEquals("https://pay.example.com/session", detail.getCheckoutPayload());

        assertThrows(ClientException.class, () -> orderService.getOrderDetail(actor, "  "));

        // 个人租户访问列表/详情统一按不存在拦截
        TenantAccessPort.TenantSnapshot personal = new TenantAccessPort.TenantSnapshot(
                100L, "Me", "PERSONAL", TenantPlanTier.FREE, 0L, 1L, 1, null, null, 0, 0, 0);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(personal);
        assertThrows(ClientException.class, () -> orderService.listOrders(actor, 1, 10));
    }

    @Test
    void txServiceCoversRenewValidationWebhookActionsSyncPaidAndBackoff() {
        UserContext actor = adminContext(1L, 100L);
        // 1. 续费与升降级校验、已过期 PENDING 幂等重放、单号碰撞耗尽重试
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(teamSnapshot(100L, TenantPlanTier.STANDARD, 2L));
        when(orderMapper.selectByTenantAndClientRequestId(eq(100L), anyString())).thenReturn(null);
        ClientException badUpgrade = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.STANDARD, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 2L, "req-same-tier"));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_TRANSITION_INVALID.code(), badUpgrade.getErrorCode());

        ClientException badRenew = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.RENEW, TenantPlanTier.PREMIUM, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 2L, "req-renew-mismatch"));
        assertEquals(BillingErrorCodeEnum.BILLING_RENEW_PLAN_MISMATCH.code(), badRenew.getErrorCode());

        BillingOrderDO expiredPending = sampleOrder("BO_EXP", 100L, BillingOrderStatus.PENDING);
        expiredPending.setExpectedPlanVersion(2L);
        expiredPending.setExpiresAt(nowShanghai().minusMinutes(5));
        when(orderMapper.selectByTenantAndClientRequestId(100L, "req-exp")).thenReturn(expiredPending);
        ClientException expReplay = assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.STANDARD, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 2L, "req-exp"));
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_STATE_INVALID.code(), expReplay.getErrorCode());

        when(tenantAccess.requireContext(actor, 100L)).thenReturn(teamSnapshot(100L, TenantPlanTier.FREE, 0L));
        when(orderMapper.selectByTenantAndClientRequestId(100L, "req-collide")).thenReturn(null);
        when(orderMapper.insert(any(BillingOrderDO.class))).thenThrow(new DuplicateKeyException("uk_order_no"));
        when(orderMapper.selectActiveByTenant(100L)).thenReturn(null);
        assertThrows(ServerException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.UPGRADE, TenantPlanTier.STANDARD, BillingCycle.MONTHLY,
                PaymentProviderType.ALIPAY, BillingCurrency.CNY, 0L, "req-collide"));

        // 2. Webhook TX1：重复已完结短路、订单不存在/IGNORED、APPROVED_READY_TO_CAPTURE、CLOSED、正常 PENDING->PAID
        BillingWebhookEventDO doneEvt = new BillingWebhookEventDO();
        doneEvt.setId(50L);
        doneEvt.setProcessStatus("PROCESSED");
        doThrow(new DuplicateKeyException("uk_provider_event"))
                .when(webhookEventMapper).insert(any(BillingWebhookEventDO.class));
        when(webhookEventMapper.selectByProviderAndEventId("STRIPE", "evt-done")).thenReturn(doneEvt);
        when(orderMapper.selectByOrderNo("BO_FUL"))
                .thenReturn(sampleOrder("BO_FUL", 100L, BillingOrderStatus.FULFILLED));
        GatewayWebhookEvent dupEvt = new GatewayWebhookEvent(
                "evt-done", "checkout.session.completed", GatewayWebhookAction.PAID,
                "BO_FUL", "cs_1", "pi_1", 29900L, "CNY", nowShanghai(), "{}");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.DUPLICATE_DONE,
                txService.recordWebhookAndApplyTx(PaymentProviderType.STRIPE, dupEvt, "d").outcome());

        // 恢复 insert 正常赋值 ID
        doReturn(1).when(webhookEventMapper).insert(any(BillingWebhookEventDO.class));
        when(orderMapper.selectByOrderNo("BO_MISSING")).thenReturn(null);
        when(orderMapper.selectByProviderAndSession("STRIPE", "cs_missing")).thenReturn(null);
        GatewayWebhookEvent missingEvt = new GatewayWebhookEvent(
                "evt-miss", "checkout.session.completed", GatewayWebhookAction.PAID,
                "BO_MISSING", "cs_missing", "pi_x", 29900L, "CNY", nowShanghai(), "{}");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.IGNORED,
                txService.recordWebhookAndApplyTx(PaymentProviderType.STRIPE, missingEvt, "d").outcome());

        // 通过 providerSessionId 定位订单并处理 IGNORED 与 CLOSED 与 APPROVED_READY_TO_CAPTURE
        BillingOrderDO bySession = sampleOrder("BO_SES", 100L, BillingOrderStatus.PENDING);
        when(orderMapper.selectByProviderAndSession("STRIPE", "cs_found")).thenReturn(bySession);
        when(orderMapper.selectByOrderNo("BO_SES")).thenReturn(bySession);
        GatewayWebhookEvent ignoredEvt = new GatewayWebhookEvent(
                "evt-ign", "payment_intent.payment_failed", GatewayWebhookAction.IGNORED,
                null, "cs_found", null, null, null, null, "{}");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.IGNORED,
                txService.recordWebhookAndApplyTx(PaymentProviderType.STRIPE, ignoredEvt, "d").outcome());

        GatewayWebhookEvent approveEvt = new GatewayWebhookEvent(
                "evt-app", "CHECKOUT.ORDER.APPROVED", GatewayWebhookAction.APPROVED_READY_TO_CAPTURE,
                null, "cs_found", null, null, null, null, "{}");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.NEEDS_CAPTURE,
                txService.recordWebhookAndApplyTx(PaymentProviderType.STRIPE, approveEvt, "d").outcome());

        GatewayWebhookEvent closedEvt = new GatewayWebhookEvent(
                "evt-cls", "checkout.session.expired", GatewayWebhookAction.CLOSED,
                "BO_SES", "cs_found", null, null, null, null, "{}");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.COMPLETED_NO_FULFILL,
                txService.recordWebhookAndApplyTx(PaymentProviderType.STRIPE, closedEvt, "d").outcome());
        verify(orderMapper).casMarkClosed(
                eq("BO_SES"), eq("PENDING"), eq(0L), eq("FAILED"), eq("checkout.session.expired"), any(), isNull());

        // 3. applySyncPaidTx：正常 PENDING->PAID、非 PAID 返 NOOP、scheduleNextRetryTx 退避
        BillingOrderDO toPay = sampleOrder("BO_PAY", 100L, BillingOrderStatus.PENDING);
        BillingOrderDO paidAfter = sampleOrder("BO_PAY", 100L, BillingOrderStatus.PAID);
        paidAfter.setProviderTradeNo("TR_OK");
        when(orderMapper.selectByOrderNo("BO_PAY")).thenReturn(toPay, paidAfter);
        when(orderMapper.casMarkPaid(eq("BO_PAY"), eq("PENDING"), eq(0L), eq("TR_OK"), eq(29900L), any(), any()))
                .thenReturn(1);
        GatewayOrderQueryResult paidQuery = new GatewayOrderQueryResult(
                GatewayPaymentState.PAID, "TR_OK", 29900L, "CNY", nowShanghai(), "OK");
        BillingOrderTxService.PaymentApplyResult paidRes = txService.applySyncPaidTx(
                "BO_PAY", PaymentProviderType.ALIPAY, paidQuery);
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT, paidRes.outcome());

        BillingOrderTxService.PaymentApplyResult noopRes = txService.applySyncPaidTx(
                "BO_PAY", PaymentProviderType.ALIPAY,
                new GatewayOrderQueryResult(GatewayPaymentState.PENDING, null, null, null, null, "WAIT"));
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.NOOP, noopRes.outcome());

        txService.scheduleNextRetryTx("BO_PAY", BillingOrderStatus.PAID, 1L, 10);
        verify(orderMapper).casScheduleNextRetry(eq("BO_PAY"), eq("PAID"), eq(1L), any());
    }

    @Test
    void txServiceEnqueuesExactPaidAmountProtectsRefundingClosedAndHandlesMissingTradeNo() {
        // 1. 金额不符（实付 100 != 应付 29900）落退款单时严格按实付 100 入库
        BillingOrderDO pendingMismatch = sampleOrder("BO_MIS_100", 100L, BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNo("BO_MIS_100")).thenReturn(pendingMismatch);
        GatewayOrderQueryResult paid100 = new GatewayOrderQueryResult(
                GatewayPaymentState.PAID, "TR_100", 100L, "CNY", nowShanghai(), "OK");
        BillingOrderTxService.PaymentApplyResult misRes =
                txService.applySyncPaidTx("BO_MIS_100", PaymentProviderType.ALIPAY, paid100);
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED, misRes.outcome());
        ArgumentCaptor<BillingRefundDO> refundCaptor = ArgumentCaptor.forClass(BillingRefundDO.class);
        verify(refundMapper).insert(refundCaptor.capture());
        assertEquals(100L, refundCaptor.getValue().getRefundAmountMinor());
        assertEquals("PENDING", refundCaptor.getValue().getStatus());

        // 2. REFUNDING / REFUNDED 收到同号 PAID 绝不跌落至 casMarkPaid；收到 TRADE_CLOSED 保持原状
        BillingOrderDO refunding = sampleOrder("BO_REF_1", 100L, BillingOrderStatus.REFUNDING);
        refunding.setProviderTradeNo("TR_R1");
        when(orderMapper.selectByOrderNo("BO_REF_1")).thenReturn(refunding);
        BillingOrderTxService.PaymentApplyResult dupRefunding = txService.applySyncPaidTx(
                "BO_REF_1", PaymentProviderType.ALIPAY,
                new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_R1", 29900L, "CNY", nowShanghai(), ""));
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED, dupRefunding.outcome());
        verify(orderMapper, never()).casMarkPaid(eq("BO_REF_1"), any(), anyLong(), any(), any(), any(), any());

        BillingOrderDO refunded = sampleOrder("BO_REF_2", 100L, BillingOrderStatus.REFUNDED);
        refunded.setProviderTradeNo("TR_R2");
        when(orderMapper.selectByOrderNo("BO_REF_2")).thenReturn(refunded);
        doReturn(1).when(webhookEventMapper).insert(any(BillingWebhookEventDO.class));
        GatewayWebhookEvent closedAfterRefund = new GatewayWebhookEvent(
                "evt-alipay-refund-close", "TRADE_CLOSED", GatewayWebhookAction.CLOSED,
                "BO_REF_2", "BO_REF_2", "TR_R2", null, null, null, "{}");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.COMPLETED_NO_FULFILL,
                txService.recordWebhookAndApplyTx(PaymentProviderType.ALIPAY, closedAfterRefund, "d").outcome());
        verify(orderMapper, never()).casMarkClosed(eq("BO_REF_2"), any(), anyLong(), any(), any(), any(), any());

        // 3. 缺失 providerTradeNo 时不插 t_billing_refund（防 NOT NULL 违约），仅写 REFUND_REQUIRED
        BillingOrderDO canceledNoTrade = sampleOrder("BO_NO_TR", 100L, BillingOrderStatus.CANCELED);
        when(orderMapper.selectByOrderNo("BO_NO_TR")).thenReturn(canceledNoTrade);
        BillingOrderTxService.PaymentApplyResult noTradeRes = txService.applySyncPaidTx(
                "BO_NO_TR", PaymentProviderType.ALIPAY,
                new GatewayOrderQueryResult(GatewayPaymentState.PAID, null, 0L, "CNY", nowShanghai(), ""));
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_REQUIRED, noTradeRes.outcome());
        assertNull(noTradeRes.refundId());

        // 4. B-14：币种不符进入退款 CAS=0 并发重试时必须透传实际 paidCurrency（EUR），严禁用 order.currency 覆盖导致误履约
        BillingOrderDO curMis1 = sampleOrder("BO_CUR_RACE", 100L, BillingOrderStatus.PENDING);
        curMis1.setVersion(0L);
        BillingOrderDO curMis2 = sampleOrder("BO_CUR_RACE", 100L, BillingOrderStatus.PENDING);
        curMis2.setVersion(1L);
        when(orderMapper.selectByOrderNo("BO_CUR_RACE")).thenReturn(curMis1, curMis2);
        when(orderMapper.casMarkRefundState(eq("BO_CUR_RACE"), eq("PENDING"), eq(0L),
                anyString(), anyString(), any(), any(), any())).thenReturn(0);
        when(orderMapper.casMarkRefundState(eq("BO_CUR_RACE"), eq("PENDING"), eq(1L),
                anyString(), eq("AMOUNT_OR_CURRENCY_MISMATCH"), eq("TR_EUR"), eq(29900L), any())).thenReturn(1);
        BillingOrderTxService.PaymentApplyResult curRaceRes = txService.applySyncPaidTx(
                "BO_CUR_RACE", PaymentProviderType.ALIPAY,
                new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_EUR", 29900L, "EUR", nowShanghai(), "OK"));
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED, curRaceRes.outcome());
        assertEquals("AMOUNT_OR_CURRENCY_MISMATCH", curRaceRes.reason());
        verify(orderMapper, never()).casMarkPaid(eq("BO_CUR_RACE"), any(), anyLong(), any(), any(), any(), any());

        // 5. B-06：已关闭的 AUTO_RENEW_INITIAL 经同步查单发现迟到付款且查单不含 providerSubId 时，兜底回读本地订阅协议并排队解约
        com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper subMapper =
                mock(com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper.class);
        BillingOrderTxService subAwareTx = new BillingOrderTxService(
                tenantAccess, orderMapper, webhookEventMapper, refundMapper, properties,
                new SimpleMeterRegistry(), subMapper, null, null, null);
        BillingOrderDO lateSubInit = sampleOrder("BO_LATE_SUB", 100L, BillingOrderStatus.EXPIRED);
        lateSubInit.setOrderSource("AUTO_RENEW_INITIAL");
        lateSubInit.setSubscriptionNo("SUB_ZOMBIE_1");
        com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO localSub =
                new com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO();
        localSub.setSubscriptionNo("SUB_ZOMBIE_1");
        localSub.setProviderSubscriptionId("AGR_LOCAL_1");
        localSub.setVersion(2L);
        when(orderMapper.selectByOrderNo("BO_LATE_SUB")).thenReturn(lateSubInit);
        when(subMapper.selectBySubscriptionNo("SUB_ZOMBIE_1")).thenReturn(localSub);
        BillingOrderTxService.PaymentApplyResult lateSubRes = subAwareTx.applySyncPaidTx(
                "BO_LATE_SUB", PaymentProviderType.ALIPAY,
                new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_LATE_S", 29900L, "CNY", nowShanghai(), "OK"));
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED, lateSubRes.outcome());
        assertEquals("SUB_ZOMBIE_1", lateSubRes.unbindSubscriptionNo());
        verify(subMapper).casEnqueueRemoteUnbind(eq("SUB_ZOMBIE_1"), eq(2L), eq("AGR_LOCAL_1"), any());
    }

    @Test
    void txServiceCoversFulfillConflictPostCloseProbeDuplicateTradesAndCasRetries() {
        // 1. markRefundAfterFulfillConflictTx：订单不存在 / 已 FULFILLED / CAS=1 自动退款开启与关闭 / CAS=0 并发已履约与已有退款单
        when(orderMapper.selectByOrderNo("BO_NONE")).thenReturn(null);
        assertNull(txService.markRefundAfterFulfillConflictTx("BO_NONE", 0L, "CONFLICT", 1L).order());

        BillingOrderDO alreadyDone = sampleOrder("BO_FC_DONE", 100L, BillingOrderStatus.FULFILLED);
        when(orderMapper.selectByOrderNo("BO_FC_DONE")).thenReturn(alreadyDone);
        assertNull(txService.markRefundAfterFulfillConflictTx("BO_FC_DONE", 0L, "CONFLICT", 2L).refundId());
        verify(webhookEventMapper).updateProcessStatus(eq(2L), eq("PROCESSED"), eq("BO_FC_DONE"), isNull(), any());

        BillingOrderDO paidConflict = sampleOrder("BO_FC_AUTO", 100L, BillingOrderStatus.PAID);
        paidConflict.setProviderTradeNo("TR_FC_1");
        paidConflict.setPaidAmountMinor(29900L);
        BillingOrderDO refundingAfter = sampleOrder("BO_FC_AUTO", 100L, BillingOrderStatus.REFUNDING);
        when(orderMapper.selectByOrderNo("BO_FC_AUTO")).thenReturn(paidConflict, refundingAfter);
        when(orderMapper.casMarkRefundState(eq("BO_FC_AUTO"), eq("PAID"), eq(0L),
                eq("REFUNDING"), eq("TENANT_INACTIVE"), isNull(), isNull(), isNull())).thenReturn(1);
        BillingOrderTxService.FulfillConflictTxResult fcAuto =
                txService.markRefundAfterFulfillConflictTx("BO_FC_AUTO", 0L, "TENANT_INACTIVE", 3L);
        assertEquals(500L, fcAuto.refundId());
        verify(webhookEventMapper).updateProcessStatus(eq(3L), eq("PROCESSED"), eq("BO_FC_AUTO"), eq("TENANT_INACTIVE"), any());

        // 自动退款关闭 -> REFUND_REQUIRED 且退款单落 MANUAL_REQUIRED
        properties.getAutoRefund().setEnabled(false);
        BillingOrderDO paidManual = sampleOrder("BO_FC_MAN", 100L, BillingOrderStatus.PAID);
        paidManual.setProviderTradeNo("TR_FC_MAN");
        paidManual.setPaidAmountMinor(29900L);
        BillingOrderDO refundReqAfter = sampleOrder("BO_FC_MAN", 100L, BillingOrderStatus.REFUND_REQUIRED);
        when(orderMapper.selectByOrderNo("BO_FC_MAN")).thenReturn(paidManual, refundReqAfter);
        when(orderMapper.casMarkRefundState(eq("BO_FC_MAN"), eq("PAID"), eq(0L),
                eq("REFUND_REQUIRED"), eq("FULFILLMENT_CONFLICT"), isNull(), isNull(), isNull())).thenReturn(1);
        BillingOrderTxService.FulfillConflictTxResult fcManual =
                txService.markRefundAfterFulfillConflictTx("BO_FC_MAN", 0L, null, 4L);
        assertEquals(500L, fcManual.refundId());
        properties.getAutoRefund().setEnabled(true);

        // CAS 返 0：并发已 FULFILLED 时不建退款单；并发已由他线程建退款单时返回既有 refundId
        BillingOrderDO racePaid = sampleOrder("BO_FC_RACE1", 100L, BillingOrderStatus.PAID);
        racePaid.setProviderTradeNo("TR_R1");
        racePaid.setPaidAmountMinor(29900L);
        when(orderMapper.selectByOrderNo("BO_FC_RACE1"))
                .thenReturn(racePaid, sampleOrder("BO_FC_RACE1", 100L, BillingOrderStatus.FULFILLED));
        when(orderMapper.casMarkRefundState(eq("BO_FC_RACE1"), eq("PAID"), eq(0L),
                anyString(), anyString(), any(), any(), any())).thenReturn(0);
        assertNull(txService.markRefundAfterFulfillConflictTx("BO_FC_RACE1", 0L, "C", 5L).refundId());

        BillingOrderDO racePaid2 = sampleOrder("BO_FC_RACE2", 100L, BillingOrderStatus.PAID);
        racePaid2.setProviderTradeNo("TR_R2");
        racePaid2.setPaidAmountMinor(29900L);
        when(orderMapper.selectByOrderNo("BO_FC_RACE2"))
                .thenReturn(racePaid2, sampleOrder("BO_FC_RACE2", 100L, BillingOrderStatus.REFUNDING));
        when(orderMapper.casMarkRefundState(eq("BO_FC_RACE2"), eq("PAID"), eq(0L),
                anyString(), anyString(), any(), any(), any())).thenReturn(0);
        BillingRefundDO existingRef = new BillingRefundDO();
        existingRef.setId(777L);
        when(refundMapper.selectByProviderAndTradeNo("ALIPAY", "TR_R2")).thenReturn(existingRef);
        assertEquals(777L, txService.markRefundAfterFulfillConflictTx("BO_FC_RACE2", 0L, "C", 6L).refundId());

        // 2. advancePostCloseProbeTx：硬截止清零 / 宽限到期非异常清零 / 网关异常退避 / 阶梯推进 / 越界封顶
        txService.advancePostCloseProbeTx(null, false);

        BillingOrderDO hardStopped = sampleOrder("BO_PR_HARD", 100L, BillingOrderStatus.CANCELED);
        hardStopped.setExpiresAt(nowShanghai().minusHours(48));
        txService.advancePostCloseProbeTx(hardStopped, true);
        verify(orderMapper).casClearNextRetry("BO_PR_HARD", "CANCELED", 0L);

        BillingOrderDO pastGrace = sampleOrder("BO_PR_GRACE", 100L, BillingOrderStatus.EXPIRED);
        pastGrace.setExpiresAt(nowShanghai().minusHours(2));
        txService.advancePostCloseProbeTx(pastGrace, false);
        verify(orderMapper).casClearNextRetry("BO_PR_GRACE", "EXPIRED", 0L);

        BillingOrderDO errRetry = sampleOrder("BO_PR_ERR", 100L, BillingOrderStatus.CANCELED);
        errRetry.setExpiresAt(nowShanghai().plusMinutes(10));
        errRetry.setRetryCount(2);
        txService.advancePostCloseProbeTx(errRetry, true);
        verify(orderMapper).casScheduleNextRetry(eq("BO_PR_ERR"), eq("CANCELED"), eq(0L), any());

        BillingOrderDO stepped = sampleOrder("BO_PR_STEP", 100L, BillingOrderStatus.CANCELED);
        stepped.setExpiresAt(nowShanghai().plusMinutes(30));
        stepped.setRetryCount(0);
        txService.advancePostCloseProbeTx(stepped, false);
        verify(orderMapper).casScheduleNextRetry(eq("BO_PR_STEP"), eq("CANCELED"), eq(0L), any());

        BillingOrderDO overStep = sampleOrder("BO_PR_OVER", 100L, BillingOrderStatus.CANCELED);
        overStep.setExpiresAt(nowShanghai().plusMinutes(30));
        overStep.setRetryCount(10);
        txService.advancePostCloseProbeTx(overStep, false);
        verify(orderMapper).casScheduleNextRetry(eq("BO_PR_OVER"), eq("CANCELED"), eq(0L), any());

        txService.clearPostCloseProbeTx("BO_PR_CLEAR", BillingOrderStatus.CANCELED, 1L);
        verify(orderMapper).casClearNextRetry("BO_PR_CLEAR", "CANCELED", 1L);

        // 3. applyPaidToOrder：PAID/REFUNDING/REFUNDED/REFUND_REQUIRED 异号双付、REFUND_REQUIRED 同号、CAS 冲突重入与耗尽
        BillingOrderDO paidDiff = sampleOrder("BO_P_DIFF", 100L, BillingOrderStatus.PAID);
        paidDiff.setProviderTradeNo("TR_OLD");
        when(orderMapper.selectByOrderNo("BO_P_DIFF")).thenReturn(paidDiff);
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_REQUIRED,
                txService.applySyncPaidTx("BO_P_DIFF", PaymentProviderType.ALIPAY,
                        new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_NEW", 29900L, "CNY", nowShanghai(), "")).outcome());

        BillingOrderDO refundingDiff = sampleOrder("BO_RF_DIFF", 100L, BillingOrderStatus.REFUNDING);
        refundingDiff.setProviderTradeNo("TR_OLD");
        when(orderMapper.selectByOrderNo("BO_RF_DIFF")).thenReturn(refundingDiff);
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_REQUIRED,
                txService.applySyncPaidTx("BO_RF_DIFF", PaymentProviderType.ALIPAY,
                        new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_NEW", 29900L, "CNY", nowShanghai(), "")).outcome());

        BillingOrderDO refundedSame = sampleOrder("BO_RFD_SAME", 100L, BillingOrderStatus.REFUNDED);
        refundedSame.setProviderTradeNo("TR_SAME");
        when(orderMapper.selectByOrderNo("BO_RFD_SAME")).thenReturn(refundedSame);
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.NOOP,
                txService.applySyncPaidTx("BO_RFD_SAME", PaymentProviderType.ALIPAY,
                        new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_SAME", 29900L, "CNY", nowShanghai(), "")).outcome());

        BillingOrderDO refundedDiff = sampleOrder("BO_RFD_DIFF", 100L, BillingOrderStatus.REFUNDED);
        refundedDiff.setProviderTradeNo("TR_SAME");
        when(orderMapper.selectByOrderNo("BO_RFD_DIFF")).thenReturn(refundedDiff);
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_REQUIRED,
                txService.applySyncPaidTx("BO_RFD_DIFF", PaymentProviderType.ALIPAY,
                        new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_OTHER", 29900L, "CNY", nowShanghai(), "")).outcome());

        BillingOrderDO refReqSame = sampleOrder("BO_RR_SAME", 100L, BillingOrderStatus.REFUND_REQUIRED);
        refReqSame.setProviderTradeNo("TR_RR");
        when(orderMapper.selectByOrderNo("BO_RR_SAME")).thenReturn(refReqSame);
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_REQUIRED,
                txService.applySyncPaidTx("BO_RR_SAME", PaymentProviderType.ALIPAY,
                        new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_RR", 29900L, "CNY", nowShanghai(), "")).outcome());

        BillingOrderDO refReqDiff = sampleOrder("BO_RR_DIFF", 100L, BillingOrderStatus.REFUND_REQUIRED);
        refReqDiff.setProviderTradeNo("TR_RR1");
        when(orderMapper.selectByOrderNo("BO_RR_DIFF")).thenReturn(refReqDiff);
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_REQUIRED,
                txService.applySyncPaidTx("BO_RR_DIFF", PaymentProviderType.ALIPAY,
                        new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_RR2", 29900L, "CNY", nowShanghai(), "")).outcome());

        // casMarkPaid 并发版本冲突耗尽抛 ServerException
        BillingOrderDO casFail = sampleOrder("BO_CAS_FAIL", 100L, BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNo("BO_CAS_FAIL")).thenReturn(casFail);
        when(orderMapper.casMarkPaid(eq("BO_CAS_FAIL"), anyString(), anyLong(), any(), any(), any(), any()))
                .thenReturn(0);
        assertThrows(ServerException.class, () -> txService.applySyncPaidTx("BO_CAS_FAIL", PaymentProviderType.ALIPAY,
                new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_CF", 29900L, "CNY", nowShanghai(), "")));

        // 退款入队遇并发 DuplicateKeyException 时回查既有退款单
        BillingOrderDO dupRefOrder = sampleOrder("BO_DUP_REF", 100L, BillingOrderStatus.CANCELED);
        when(orderMapper.selectByOrderNo("BO_DUP_REF")).thenReturn(dupRefOrder);
        when(refundMapper.selectByProviderAndTradeNo("ALIPAY", "TR_DUP_R")).thenReturn(null, existingRef);
        when(refundMapper.insert(any(BillingRefundDO.class))).thenThrow(new DuplicateKeyException("uk_provider_trade"));
        BillingOrderTxService.PaymentApplyResult dupRefRes = txService.applySyncPaidTx("BO_DUP_REF",
                PaymentProviderType.ALIPAY,
                new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_DUP_R", 29900L, "CNY", nowShanghai(), ""));
        assertEquals(777L, dupRefRes.refundId());

        // markClosedTx 无 probe 重载与 markInitFailedTx
        txService.markClosedTx("BO_CLOSE_1", BillingOrderStatus.PENDING, 0L, BillingOrderStatus.FAILED, "CLOSED");
        txService.markInitFailedTx("BO_INIT_F", 0L, "GATEWAY_REJECTED");
        verify(orderMapper).casMarkClosed(eq("BO_INIT_F"), eq("INIT"), eq(0L), eq("FAILED"), eq("GATEWAY_REJECTED"), any(), isNull());
    }

    @Test
    void orderServiceCoversRuntimeWrapRefundDedupLockDegradationAndValidationEdges() throws Exception {
        UserContext actor = adminContext(1L, 100L);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(teamSnapshot(100L, TenantPlanTier.FREE, 0L));

        // 1. parsePlanVersion 空白 / 负数 / 非数字、blank orderNo、null actor 校验
        BillingOrderCreateReqDTO badVer1 = createReq("req-bv1");
        badVer1.setExpectedPlanVersion(" ");
        assertEquals(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(),
                assertThrows(ClientException.class, () -> orderService.createOrder(actor, badVer1)).getErrorCode());
        BillingOrderCreateReqDTO badVer2 = createReq("req-bv2");
        badVer2.setExpectedPlanVersion("-1");
        assertEquals(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(),
                assertThrows(ClientException.class, () -> orderService.createOrder(actor, badVer2)).getErrorCode());
        BillingOrderCreateReqDTO badVer3 = createReq("req-bv3");
        badVer3.setExpectedPlanVersion("abc");
        assertEquals(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(),
                assertThrows(ClientException.class, () -> orderService.createOrder(actor, badVer3)).getErrorCode());
        assertEquals(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(),
                assertThrows(ClientException.class, () -> orderService.createOrder(null, createReq("req-na"))).getErrorCode());
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND.code(),
                assertThrows(ClientException.class, () -> orderService.getOrderDetail(actor, "   ")).getErrorCode());

        // 2. listOrders 同单多笔退款摘要按最新一条去重（putIfAbsent）
        BillingOrderDO row1 = sampleOrder("BO_DEDUP_1", 100L, BillingOrderStatus.REFUNDED);
        when(orderMapper.countByTenant(100L)).thenReturn(1L);
        when(orderMapper.selectPageByTenant(100L, 0, 20)).thenReturn(List.of(row1));
        BillingRefundDO newerRef = new BillingRefundDO();
        newerRef.setId(20L);
        newerRef.setOrderNo("BO_DEDUP_1");
        newerRef.setRefundNo("BR_NEW");
        newerRef.setStatus("SUCCEEDED");
        newerRef.setRefundAmountMinor(29900L);
        BillingRefundDO olderRef = new BillingRefundDO();
        olderRef.setId(10L);
        olderRef.setOrderNo("BO_DEDUP_1");
        olderRef.setRefundNo("BR_OLD");
        olderRef.setStatus("FAILED");
        olderRef.setRefundAmountMinor(29900L);
        when(refundMapper.selectByOrderNos(List.of("BO_DEDUP_1"))).thenReturn(List.of(newerRef, olderRef));
        var pageResp = orderService.listOrders(actor, 0, 0);
        assertEquals(1, pageResp.getItems().size());
        assertEquals("BR_NEW", pageResp.getItems().get(0).getRefundNo());

        // 3. createCheckout 抛出非 ServerException RuntimeException 时包装为 ServerException(BILLING_GATEWAY_ERROR)且保留 INIT
        when(tenantAccess.lockActiveTenantForUpdate(100L)).thenReturn(teamSnapshot(100L, TenantPlanTier.FREE, 0L));
        when(orderMapper.selectByTenantAndClientRequestId(eq(100L), anyString())).thenReturn(null);
        when(orderMapper.selectActiveByTenant(100L)).thenReturn(null);
        when(orderMapper.insert(any(BillingOrderDO.class))).thenReturn(1);
        doThrow(new IllegalStateException("unexpected sdk npe")).when(alipayGateway).createCheckout(any());
        ServerException wrapped = assertThrows(ServerException.class,
                () -> orderService.createOrder(actor, createReq("req-wrap-rt")));
        assertEquals(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR.code(), wrapped.getErrorCode());

        // 4. redissonClient.getLock 抛异常时降级直走 DB；lock.tryLock 被中断时抛 ServerException；unlock 异常被吞并
        doReturn(new GatewayCheckoutResult("S_DEG", CheckoutType.REDIRECT_URL, "https://pay.example.com/deg"))
                .when(alipayGateway).createCheckout(any());
        when(orderMapper.casMarkPending(anyString(), eq(0L), anyString(), anyString(), anyString(), any())).thenReturn(1);
        when(orderMapper.selectByOrderNo(anyString())).thenAnswer(inv -> {
            BillingOrderDO o = sampleOrder(inv.getArgument(0), 100L, BillingOrderStatus.PENDING);
            o.setProviderSessionId("S_DEG");
            return o;
        });
        doThrow(new RuntimeException("redis unavailable")).when(redissonClient).getLock(anyString());
        assertEquals("PENDING", orderService.createOrder(actor, createReq("req-getlock-deg")).getStatus());

        RLock customLock = mock(RLock.class);
        doReturn(customLock).when(redissonClient).getLock(anyString());
        doThrow(new InterruptedException("stop")).when(customLock).tryLock(2L, java.util.concurrent.TimeUnit.SECONDS);
        assertThrows(ServerException.class, () -> orderService.createOrder(actor, createReq("req-intr")));
        assertTrue(Thread.interrupted());

        doReturn(true).when(customLock).tryLock(2L, java.util.concurrent.TimeUnit.SECONDS);
        doThrow(new RuntimeException("unlock fail")).when(customLock).unlock();
        assertEquals("PENDING", orderService.createOrder(actor, createReq("req-unlock-err")).getStatus());
    }

    private BillingOrderCreateReqDTO createReq(String clientReqId) {
        BillingOrderCreateReqDTO req = new BillingOrderCreateReqDTO();
        req.setOrderType("UPGRADE");
        req.setTargetPlan("STANDARD");
        req.setBillingCycle("MONTHLY");
        req.setProvider("ALIPAY");
        req.setExpectedPlanVersion("0");
        req.setClientRequestId(clientReqId);
        return req;
    }

    private UserContext adminContext(Long userId, Long tenantId) {
        return new UserContext().setUserId(userId).setCurrentTenantId(tenantId).setRole("SUPER_ADMIN");
    }

    private TenantAccessPort.TenantSnapshot teamSnapshot(Long tenantId, TenantPlanTier tier, Long version) {
        return new TenantAccessPort.TenantSnapshot(
                tenantId, "Team", "TEAM", tier, version, 1L, 1, null, null, 0, 0, 0);
    }

    private BillingOrderDO sampleOrder(String orderNo, Long tenantId, BillingOrderStatus status) {
        BillingOrderDO order = new BillingOrderDO();
        order.setOrderNo(orderNo);
        order.setTenantId(tenantId);
        order.setOperatorId(1L);
        order.setOrderType("UPGRADE");
        order.setFromPlanTier("FREE");
        order.setTargetPlanTier("STANDARD");
        order.setBillingCycle("MONTHLY");
        order.setExpectedPlanVersion(0L);
        order.setProvider("ALIPAY");
        order.setCurrency("CNY");
        order.setAmountMinor(29900L);
        order.setStatus(status.name());
        order.setExpiresAt(nowShanghai().plusMinutes(30));
        order.setVersion(0L);
        order.setRetryCount(0);
        return order;
    }

    private static LocalDateTime nowShanghai() {
        return LocalDateTime.now(SHANGHAI);
    }
}
