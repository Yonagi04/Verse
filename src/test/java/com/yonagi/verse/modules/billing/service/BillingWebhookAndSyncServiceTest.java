package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCloseOutcome;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAck;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.domain.gateway.WebhookVerificationException;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingWebhookEventMapper;
import com.yonagi.verse.modules.billing.job.BillingOrderCompensationJob;
import com.yonagi.verse.modules.billing.job.BillingWebhookCleanupJob;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNotNull;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BillingWebhookAndSyncServiceTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private PaymentGateway gateway;
    private BillingOrderTxService txService;
    private TenantPlanFulfillmentPort fulfillmentPort;
    private BillingRefundCoordinator refundCoordinator;
    private BillingFulfillmentCoordinator coordinator;
    private BillingWebhookService webhookService;
    private BillingOrderMapper orderMapper;
    private BillingRefundMapper refundMapper;
    private BillingProperties properties;
    private TenantAccessPort tenantAccess;
    private StringRedisTemplate redisTemplate;
    private BillingSyncService syncService;

    @BeforeEach
    void setUp() {
        gateway = mock(PaymentGateway.class);
        when(gateway.provider()).thenReturn(PaymentProviderType.ALIPAY);
        when(gateway.currency()).thenReturn(BillingCurrency.CNY);
        when(gateway.checkoutType()).thenReturn(CheckoutType.REDIRECT_URL);
        when(gateway.isCheckoutEnabled()).thenReturn(false);
        when(gateway.isSettlementConfigured()).thenReturn(true);
        when(gateway.supportsRemoteClose()).thenReturn(true);
        when(gateway.guaranteesPreAuthRemoteClose()).thenReturn(false);
        when(gateway.ackSuccess()).thenReturn(new GatewayWebhookAck(200, "text/plain;charset=UTF-8", "success"));
        when(gateway.ackFailure(anyInt(), anyString())).thenAnswer(inv ->
                new GatewayWebhookAck(inv.getArgument(0), "text/plain;charset=UTF-8", "failure"));

        txService = mock(BillingOrderTxService.class);
        fulfillmentPort = mock(TenantPlanFulfillmentPort.class);
        refundCoordinator = mock(BillingRefundCoordinator.class);
        orderMapper = mock(BillingOrderMapper.class);
        refundMapper = mock(BillingRefundMapper.class);
        properties = new BillingProperties();

        coordinator = new BillingFulfillmentCoordinator(
                fulfillmentPort, txService, refundCoordinator, orderMapper);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        BillingGatewayRegistry registry = new BillingGatewayRegistry(List.of(gateway));

        webhookService = new BillingWebhookService(
                registry, txService, coordinator, refundCoordinator, meterRegistry);

        tenantAccess = mock(TenantAccessPort.class);
        redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

        syncService = new BillingSyncService(
                orderMapper, refundMapper, txService, coordinator, refundCoordinator,
                registry, properties, tenantAccess, redisTemplate, meterRegistry);
    }

    @Test
    void webhookRejectsInvalidSignatureWithoutDbCallsAndAcceptsInFlightWhenCheckoutStopped() {
        GatewayWebhookRequest req = new GatewayWebhookRequest(
                "alipay", "sign=bad".getBytes(StandardCharsets.UTF_8),
                "application/x-www-form-urlencoded", "UTF-8", Map.of());

        when(gateway.parseAndVerifyWebhook(req))
                .thenThrow(new WebhookVerificationException(400, "INVALID_SIGNATURE", "bad sign"));
        GatewayWebhookAck badAck = webhookService.handleWebhook(req);
        assertEquals(400, badAck.httpStatus());
        assertEquals("failure", badAck.body());
        verify(txService, never()).recordWebhookAndApplyTx(any(), any(), anyString());

        GatewayWebhookEvent validEvent = new GatewayWebhookEvent(
                "notify-1", "TRADE_SUCCESS", GatewayWebhookAction.PAID,
                "BO_INFLIGHT", "BO_INFLIGHT", "T_1", 29900L, "CNY", nowShanghai(), "{}");
        doReturn(validEvent).when(gateway).parseAndVerifyWebhook(req);
        BillingOrderDO paid = order("BO_INFLIGHT", BillingOrderStatus.PAID);
        when(txService.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(validEvent), anyString()))
                .thenReturn(BillingOrderTxService.WebhookTxResult.readyForFulfillment(10L, paid));
        when(fulfillmentPort.fulfillPaidOrder(any())).thenReturn(TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.FREE, TenantPlanTier.STANDARD, 1L, nowShanghai().plusMonths(1)));
        when(txService.markFulfilledTx("BO_INFLIGHT", 0L, 10L))
                .thenReturn(order("BO_INFLIGHT", BillingOrderStatus.FULFILLED));

        GatewayWebhookAck okAck = webhookService.handleWebhook(req);
        assertEquals(200, okAck.httpStatus());
        assertEquals("success", okAck.body());
        verify(txService).markFulfilledTx("BO_INFLIGHT", 0L, 10L);
    }

    @Test
    void webhookReturns500OnTransientFulfillErrorAndTriggersAutoRefundOnConflictAndLatePay() {
        GatewayWebhookRequest req = new GatewayWebhookRequest(
                "alipay", "sign=ok".getBytes(StandardCharsets.UTF_8),
                "application/x-www-form-urlencoded", "UTF-8", Map.of());
        GatewayWebhookEvent event = new GatewayWebhookEvent(
                "notify-2", "TRADE_SUCCESS", GatewayWebhookAction.PAID,
                "BO_TX2", "BO_TX2", "T_2", 29900L, "CNY", nowShanghai(), "{}");
        when(gateway.parseAndVerifyWebhook(req)).thenReturn(event);
        BillingOrderDO paid = order("BO_TX2", BillingOrderStatus.PAID);
        when(txService.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(event), anyString()))
                .thenReturn(BillingOrderTxService.WebhookTxResult.readyForFulfillment(11L, paid));

        doThrow(new ServerException("redis fence error")).when(fulfillmentPort).fulfillPaidOrder(any());
        GatewayWebhookAck retryAck = webhookService.handleWebhook(req);
        assertEquals(500, retryAck.httpStatus());

        // 永久履约冲突 -> TX3 落库退款单 -> 非阻塞调用 refundCoordinator -> 仍返 HTTP 200
        doReturn(TenantPlanFulfillmentResult.permanentConflict(TenantPlanTier.PREMIUM, "TENANT_INACTIVE"))
                .when(fulfillmentPort).fulfillPaidOrder(any());
        when(txService.markRefundAfterFulfillConflictTx("BO_TX2", 0L, "TENANT_INACTIVE", 11L))
                .thenReturn(new BillingOrderTxService.FulfillConflictTxResult(
                        order("BO_TX2", BillingOrderStatus.REFUNDING), 88L));
        when(orderMapper.selectByOrderNo("BO_TX2")).thenReturn(order("BO_TX2", BillingOrderStatus.REFUNDED));

        GatewayWebhookAck conflictAck = webhookService.handleWebhook(req);
        assertEquals(200, conflictAck.httpStatus());
        verify(refundCoordinator).executeRefundIfEnabled(88L);
    }

    @Test
    void cancelRechecksAfterCloseFailureSchedulesProbeOnlyOnUncreatedAlipayAndHandlesConcurrentPaid() {
        UserContext actor = new UserContext().setUserId(1L).setCurrentTenantId(100L).setRole("ADMIN");
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(new TenantAccessPort.TenantSnapshot(
                100L, "Team", "TEAM", TenantPlanTier.FREE, 0L, 1L, 1, null, null, 0, 0, 0));

        // 1. 关单失败时二次查单发现用户已付款 -> 转走履约而非取消
        BillingOrderDO pending = order("BO_RACE_CANCEL", BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNoAndTenant("BO_RACE_CANCEL", 100L)).thenReturn(pending);
        when(gateway.queryOrder("BO_RACE_CANCEL", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.PENDING, null, null, null, null, "WAIT"))
                .thenReturn(new GatewayOrderQueryResult(
                        GatewayPaymentState.PAID, "T_PAID", 29900L, "CNY", nowShanghai(), "SUCCESS"));
        when(gateway.closeOrder("BO_RACE_CANCEL", "S1")).thenReturn(GatewayCloseOutcome.FAILED);
        BillingOrderDO paid = order("BO_RACE_CANCEL", BillingOrderStatus.PAID);
        BillingOrderDO fulfilled = order("BO_RACE_CANCEL", BillingOrderStatus.FULFILLED);
        when(txService.applySyncPaidTx(eq("BO_RACE_CANCEL"), eq(PaymentProviderType.ALIPAY), any()))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT, paid, null, null));
        when(fulfillmentPort.fulfillPaidOrder(any())).thenReturn(TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.FREE, TenantPlanTier.STANDARD, 1L, nowShanghai().plusMonths(1)));
        when(txService.markFulfilledTx("BO_RACE_CANCEL", 0L, null)).thenReturn(fulfilled);

        BillingOrderDetailRespDTO cancelRes = syncService.cancelOrder(actor, "BO_RACE_CANCEL");
        assertEquals("FULFILLED", cancelRes.getStatus());

        // 2. 支付宝未建单取消（NOT_FOUND_ON_PROVIDER）写入关闭后延迟巡检时间；Stripe（guaranteesPreAuthRemoteClose=true）置空
        BillingOrderDO alipayUncreated = order("BO_ALI_NEW", BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNoAndTenant("BO_ALI_NEW", 100L)).thenReturn(alipayUncreated);
        when(gateway.queryOrder("BO_ALI_NEW", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.NOT_FOUND, null, null, null, null, "404"));
        when(gateway.closeOrder("BO_ALI_NEW", "S1")).thenReturn(GatewayCloseOutcome.NOT_FOUND_ON_PROVIDER);
        when(txService.markClosedTx(eq("BO_ALI_NEW"), eq(BillingOrderStatus.PENDING), eq(0L),
                eq(BillingOrderStatus.CANCELED), eq("USER_CANCELED"), isNotNull()))
                .thenReturn(order("BO_ALI_NEW", BillingOrderStatus.CANCELED));

        BillingOrderDetailRespDTO aliCanceled = syncService.cancelOrder(actor, "BO_ALI_NEW");
        assertEquals("CANCELED", aliCanceled.getStatus());
        verify(txService).markClosedTx(eq("BO_ALI_NEW"), eq(BillingOrderStatus.PENDING), eq(0L),
                eq(BillingOrderStatus.CANCELED), eq("USER_CANCELED"), isNotNull());

        // 3. markClosedTx 遭遇并发 PAID 时自动衔接履约不误报取消
        BillingOrderDO raceMark = order("BO_RACE_MARK", BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNoAndTenant("BO_RACE_MARK", 100L)).thenReturn(raceMark);
        when(gateway.guaranteesPreAuthRemoteClose()).thenReturn(true);
        when(gateway.queryOrder("BO_RACE_MARK", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.PENDING, null, null, null, null, "WAIT"));
        when(gateway.closeOrder("BO_RACE_MARK", "S1")).thenReturn(GatewayCloseOutcome.CLOSED_CONFIRMED);
        when(txService.markClosedTx(eq("BO_RACE_MARK"), eq(BillingOrderStatus.PENDING), eq(0L),
                eq(BillingOrderStatus.CANCELED), eq("USER_CANCELED"), isNull()))
                .thenReturn(order("BO_RACE_MARK", BillingOrderStatus.PAID));
        when(txService.markFulfilledTx("BO_RACE_MARK", 0L, null))
                .thenReturn(order("BO_RACE_MARK", BillingOrderStatus.FULFILLED));

        assertEquals("FULFILLED", syncService.cancelOrder(actor, "BO_RACE_MARK").getStatus());
    }

    @Test
    void syncOnCanceledDetectsLatePayTriggersAutoRefundAndProbePreservesCanceledOnClosed() {
        UserContext actor = new UserContext().setUserId(1L).setCurrentTenantId(100L).setRole("ADMIN");
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(new TenantAccessPort.TenantSnapshot(
                100L, "Team", "TEAM", TenantPlanTier.FREE, 0L, 1L, 1, null, null, 0, 0, 0));

        // 1. 已取消订单在 24h 内被 /sync 核查到迟到付款 -> 入队并触发自动退款 -> 返回 REFUNDED 与 refundNo
        BillingOrderDO canceled = order("BO_LATE", BillingOrderStatus.CANCELED);
        canceled.setCreateTime(nowShanghai().minusMinutes(5));
        when(orderMapper.selectByOrderNoAndTenant("BO_LATE", 100L)).thenReturn(canceled);
        when(gateway.queryOrder("BO_LATE", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(
                        GatewayPaymentState.PAID, "TR_LATE", 29900L, "CNY", nowShanghai(), "SUCCESS"));
        when(txService.applySyncPaidTx(eq("BO_LATE"), eq(PaymentProviderType.ALIPAY), any()))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED,
                        order("BO_LATE", BillingOrderStatus.REFUNDING), 99L, "LATE_PAID_AFTER_CLOSED"));
        when(orderMapper.selectByOrderNo("BO_LATE")).thenReturn(order("BO_LATE", BillingOrderStatus.REFUNDED));
        BillingRefundDO refundRow = new BillingRefundDO();
        refundRow.setRefundNo("BR_LATE_99");
        refundRow.setStatus("SUCCEEDED");
        refundRow.setRefundAmountMinor(29900L);
        refundRow.setRefundedAt(nowShanghai());
        when(refundMapper.selectLatestByOrderNo("BO_LATE")).thenReturn(refundRow);

        BillingOrderDetailRespDTO resp = syncService.syncOrder(actor, "BO_LATE");
        assertEquals("REFUNDED", resp.getStatus());
        assertEquals("BR_LATE_99", resp.getRefundNo());
        assertEquals("299.00", resp.getRefundDisplayAmount());
        verify(refundCoordinator).executeRefundIfEnabled(99L);

        // 2. probeClosedOrderForLatePayment 遇 CLOSED 保持原 CANCELED 状态（绝不覆写为 FAILED）并清空巡检
        BillingOrderDO closedProbe = order("BO_PROBE_CLOSED", BillingOrderStatus.CANCELED);
        when(gateway.queryOrder("BO_PROBE_CLOSED", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.CLOSED, null, null, null, null, "CLOSED"));
        syncService.probeClosedOrderForLatePayment(closedProbe, true);
        verify(txService).clearPostCloseProbeTx("BO_PROBE_CLOSED", BillingOrderStatus.CANCELED, 0L);
        verify(txService, never()).markClosedTx(eq("BO_PROBE_CLOSED"), any(), anyLong(), any(), any(), any());
    }

    @Test
    void compensationJobExecutesInStrictFinancialPriorityOrder() throws Exception {
        BillingProperties props = new BillingProperties();
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(0L, java.util.concurrent.TimeUnit.SECONDS)).thenReturn(true);

        BillingOrderDO stuckPaid = order("BO_STUCK", BillingOrderStatus.PAID);
        BillingRefundDO dueRefund = new BillingRefundDO();
        dueRefund.setId(77L);
        BillingOrderDO canceledProbe = order("BO_PROBE_JOB", BillingOrderStatus.CANCELED);

        when(orderMapper.selectDueForCompensation(eq("PAID"), any(), anyInt())).thenReturn(List.of(stuckPaid));
        when(refundMapper.selectDueForRetry(eq("PENDING"), any(), anyInt())).thenReturn(List.of(dueRefund));
        when(refundMapper.selectDueForRetry(eq("PROCESSING"), any(), anyInt())).thenReturn(List.of());
        when(orderMapper.selectDueForCompensation(eq("INIT"), any(), anyInt())).thenReturn(List.of());
        when(orderMapper.selectDueForCompensation(eq("PENDING"), any(), anyInt())).thenReturn(List.of());
        when(orderMapper.selectDueForCompensation(eq("CANCELED"), any(), eq(5))).thenReturn(List.of(canceledProbe));
        when(orderMapper.selectDueForCompensation(eq("EXPIRED"), any(), eq(5))).thenReturn(List.of());

        when(fulfillmentPort.fulfillPaidOrder(any())).thenThrow(new ServerException("transient db error"));
        when(gateway.queryOrder("BO_PROBE_JOB", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.NOT_FOUND, null, null, null, null, "404"));

        BillingOrderCompensationJob job = new BillingOrderCompensationJob(
                props, orderMapper, refundMapper, syncService, refundCoordinator, txService,
                redisson, new SimpleMeterRegistry());
        job.runCompensationCycle();

        InOrder phaseOrder = inOrder(orderMapper, refundMapper, refundCoordinator, txService);
        phaseOrder.verify(orderMapper).selectDueForCompensation(eq("PAID"), any(), anyInt());
        phaseOrder.verify(txService).scheduleNextRetryTx("BO_STUCK", BillingOrderStatus.PAID, 0L, 0);
        phaseOrder.verify(refundMapper).selectDueForRetry(eq("PENDING"), any(), anyInt());
        phaseOrder.verify(refundCoordinator).executeRefundIfEnabled(77L);
        phaseOrder.verify(orderMapper).selectDueForCompensation(eq("CANCELED"), any(), eq(5));
        phaseOrder.verify(txService).advancePostCloseProbeTx(canceledProbe, false);
        verify(lock).unlock();
        verify(lock, never()).isHeldByCurrentThread();
    }

    @Test
    void webhookServiceCoversUnknownProviderAllOutcomesAndRefundTrigger() {
        GatewayWebhookRequest unknown = new GatewayWebhookRequest(
                "unknown_pay", "{}".getBytes(StandardCharsets.UTF_8), "application/json", "UTF-8", Map.of());
        assertEquals(400, webhookService.handleWebhook(unknown).httpStatus());

        GatewayWebhookRequest req = new GatewayWebhookRequest(
                "alipay", "sign=ok".getBytes(StandardCharsets.UTF_8),
                "application/x-www-form-urlencoded", "UTF-8", Map.of());
        GatewayWebhookEvent evt = new GatewayWebhookEvent(
                "notify-dup", "TRADE_SUCCESS", GatewayWebhookAction.PAID,
                "BO_D", "S1", "T1", 29900L, "CNY", nowShanghai(), "{}");
        doReturn(evt).when(gateway).parseAndVerifyWebhook(req);
        BillingOrderDO active = order("BO_D", BillingOrderStatus.PENDING);

        when(txService.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(evt), anyString()))
                .thenReturn(BillingOrderTxService.WebhookTxResult.duplicateDone(1L, active))
                .thenReturn(BillingOrderTxService.WebhookTxResult.ignored(2L, active))
                .thenReturn(BillingOrderTxService.WebhookTxResult.completedNoFulfill(3L, active))
                .thenReturn(BillingOrderTxService.WebhookTxResult.refundAction(4L, active, 66L, "LATE_PAID"));

        assertEquals(200, webhookService.handleWebhook(req).httpStatus());
        assertEquals(200, webhookService.handleWebhook(req).httpStatus());
        assertEquals(200, webhookService.handleWebhook(req).httpStatus());
        assertEquals(200, webhookService.handleWebhook(req).httpStatus());
        verify(refundCoordinator).executeRefundIfEnabled(66L);
    }

    @Test
    void webhookCleanupJobDeletesProcessedAndIgnoredWithinRowCapAndUnlocks() throws Exception {
        BillingProperties props = new BillingProperties();
        props.getWebhookCleanup().setRetentionDays(180);
        props.getWebhookCleanup().setBatchSize(50);
        props.getWebhookCleanup().setMaxRowsPerRun(100);

        BillingWebhookEventMapper eventMapper = mock(BillingWebhookEventMapper.class);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);

        BillingWebhookCleanupJob job = new BillingWebhookCleanupJob(props, eventMapper, redisson);

        when(lock.tryLock(0L, java.util.concurrent.TimeUnit.SECONDS)).thenReturn(false);
        job.cleanupExpiredEvents();
        verify(eventMapper, never()).selectExpiredIdsByStatus(anyString(), any(), anyInt());

        when(lock.tryLock(0L, java.util.concurrent.TimeUnit.SECONDS)).thenReturn(true);
        when(eventMapper.selectExpiredIdsByStatus(eq("PROCESSED"), any(), eq(50))).thenReturn(List.of(1L, 2L, 3L));
        when(eventMapper.selectExpiredIdsByStatus(eq("IGNORED"), any(), eq(50))).thenReturn(List.of(4L));
        when(eventMapper.deleteByIds(List.of(1L, 2L, 3L))).thenReturn(3);
        when(eventMapper.deleteByIds(List.of(4L))).thenReturn(1);

        job.cleanupExpiredEvents();

        verify(eventMapper).deleteByIds(List.of(1L, 2L, 3L));
        verify(eventMapper).deleteByIds(List.of(4L));
        verify(lock).unlock();
        verify(lock, never()).isHeldByCurrentThread();
    }

    private BillingOrderDO order(String orderNo, BillingOrderStatus status) {
        BillingOrderDO o = new BillingOrderDO();
        o.setOrderNo(orderNo);
        o.setTenantId(100L);
        o.setOperatorId(1L);
        o.setOrderType("UPGRADE");
        o.setFromPlanTier("FREE");
        o.setTargetPlanTier("STANDARD");
        o.setBillingCycle("MONTHLY");
        o.setProvider("ALIPAY");
        o.setCurrency("CNY");
        o.setAmountMinor(29900L);
        o.setProviderSessionId("S1");
        o.setStatus(status.name());
        o.setExpiresAt(nowShanghai().plusMinutes(20));
        o.setCreateTime(nowShanghai().minusMinutes(1));
        o.setVersion(0L);
        o.setRetryCount(0);
        return o;
    }

    private static LocalDateTime nowShanghai() {
        return LocalDateTime.now(SHANGHAI);
    }
}
