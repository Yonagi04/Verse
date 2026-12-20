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
        when(txService.markClosedWithResultTx(eq("BO_ALI_NEW"), eq(BillingOrderStatus.PENDING), eq(0L),
                eq(BillingOrderStatus.CANCELED), eq("USER_CANCELED"), isNotNull()))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(order("BO_ALI_NEW", BillingOrderStatus.CANCELED), true));

        BillingOrderDetailRespDTO aliCanceled = syncService.cancelOrder(actor, "BO_ALI_NEW");
        assertEquals("CANCELED", aliCanceled.getStatus());
        verify(txService).markClosedWithResultTx(eq("BO_ALI_NEW"), eq(BillingOrderStatus.PENDING), eq(0L),
                eq(BillingOrderStatus.CANCELED), eq("USER_CANCELED"), isNotNull());

        // 3. markClosedWithResultTx 遭遇并发 PAID（transitioned=false）时自动衔接履约不误报取消
        BillingOrderDO raceMark = order("BO_RACE_MARK", BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNoAndTenant("BO_RACE_MARK", 100L)).thenReturn(raceMark);
        when(gateway.guaranteesPreAuthRemoteClose()).thenReturn(true);
        when(gateway.queryOrder("BO_RACE_MARK", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.PENDING, null, null, null, null, "WAIT"));
        when(gateway.closeOrder("BO_RACE_MARK", "S1")).thenReturn(GatewayCloseOutcome.CLOSED_CONFIRMED);
        when(txService.markClosedWithResultTx(eq("BO_RACE_MARK"), eq(BillingOrderStatus.PENDING), eq(0L),
                eq(BillingOrderStatus.CANCELED), eq("USER_CANCELED"), isNull()))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(order("BO_RACE_MARK", BillingOrderStatus.PAID), false));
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
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(eventMapper.selectExpiredIdsByStatus(eq("PROCESSED"), any(), eq(50))).thenReturn(List.of(1L, 2L, 3L));
        when(eventMapper.selectExpiredIdsByStatus(eq("IGNORED"), any(), eq(50))).thenReturn(List.of(4L));
        when(eventMapper.deleteByIds(List.of(1L, 2L, 3L))).thenReturn(3);
        when(eventMapper.deleteByIds(List.of(4L))).thenReturn(1);

        job.cleanupExpiredEvents();

        verify(eventMapper).deleteByIds(List.of(1L, 2L, 3L));
        verify(eventMapper).deleteByIds(List.of(4L));
        verify(lock).isHeldByCurrentThread();
        verify(lock).unlock();
    }

    @Test
    void syncServiceCoversAllOrderStatesDebounceCancelErrorsAndExpireCompensation() {
        UserContext actor = new UserContext().setUserId(1L).setCurrentTenantId(100L).setRole("ADMIN");
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(new TenantAccessPort.TenantSnapshot(
                100L, "Team", "TEAM", TenantPlanTier.FREE, 0L, 1L, 1, null, null, 0, 0, 0));

        // 1. 终态直接返回不触发防抖；5 秒防抖拒绝返 BILLING_RATE_LIMITED；Redis 故障平滑降级
        BillingOrderDO fulfilled = order("BO_S_DONE", BillingOrderStatus.FULFILLED);
        when(orderMapper.selectByOrderNoAndTenant("BO_S_DONE", 100L)).thenReturn(fulfilled);
        assertEquals("FULFILLED", syncService.syncOrder(actor, "BO_S_DONE").getStatus());

        BillingOrderDO paid = order("BO_S_PAID", BillingOrderStatus.PAID);
        when(orderMapper.selectByOrderNoAndTenant("BO_S_PAID", 100L)).thenReturn(paid);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = redisTemplate.opsForValue();
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        ClientException rateEx = assertThrows(ClientException.class, () -> syncService.syncOrder(actor, "BO_S_PAID"));
        assertEquals(BillingErrorCodeEnum.BILLING_RATE_LIMITED.code(), rateEx.getErrorCode());

        // Redis 防抖异常降级后继续履约 PAID 单
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));
        when(fulfillmentPort.fulfillPaidOrder(any())).thenReturn(TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.FREE, TenantPlanTier.STANDARD, 1L, nowShanghai().plusMonths(1)));
        when(txService.markFulfilledTx("BO_S_PAID", 0L, null)).thenReturn(order("BO_S_PAID", BillingOrderStatus.FULFILLED));
        assertEquals("FULFILLED", syncService.syncOrder(actor, "BO_S_PAID").getStatus());
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

        // 2. REFUNDING / 超过 24h 的 CANCELED / PENDING 查单 CLOSED 与 APPROVED_READY_TO_CAPTURE
        BillingOrderDO refunding = order("BO_S_REF", BillingOrderStatus.REFUNDING);
        when(orderMapper.selectByOrderNoAndTenant("BO_S_REF", 100L)).thenReturn(refunding);
        BillingRefundDO ref = new BillingRefundDO();
        ref.setId(301L);
        ref.setStatus("PROCESSING");
        when(refundMapper.selectLatestByOrderNo("BO_S_REF")).thenReturn(ref);
        when(orderMapper.selectByOrderNo("BO_S_REF")).thenReturn(refunding);
        assertEquals("REFUNDING", syncService.syncOrder(actor, "BO_S_REF").getStatus());
        verify(refundCoordinator).syncOrExecuteRefund(301L);

        BillingOrderDO oldCanceled = order("BO_S_OLD_C", BillingOrderStatus.CANCELED);
        oldCanceled.setCreateTime(nowShanghai().minusHours(30));
        when(orderMapper.selectByOrderNoAndTenant("BO_S_OLD_C", 100L)).thenReturn(oldCanceled);
        assertEquals("CANCELED", syncService.syncOrder(actor, "BO_S_OLD_C").getStatus());
        verify(gateway, never()).queryOrder(eq("BO_S_OLD_C"), any(), any());

        BillingOrderDO activeClosed = order("BO_S_CLS", BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNoAndTenant("BO_S_CLS", 100L)).thenReturn(activeClosed);
        when(gateway.queryOrder("BO_S_CLS", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.CLOSED, null, null, null, null, "CLOSED"));
        when(txService.markClosedWithResultTx("BO_S_CLS", BillingOrderStatus.PENDING, 0L,
                BillingOrderStatus.FAILED, "PROVIDER_CLOSED", null))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(order("BO_S_CLS", BillingOrderStatus.FAILED), true));
        assertEquals("FAILED", syncService.syncOrder(actor, "BO_S_CLS").getStatus());

        BillingOrderDO captureOrder = order("BO_S_CAP", BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNoAndTenant("BO_S_CAP", 100L)).thenReturn(captureOrder);
        when(gateway.queryOrder("BO_S_CAP", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.APPROVED_READY_TO_CAPTURE, null, null, null, null, "APPROVED"));
        GatewayOrderQueryResult capturedPaid = new GatewayOrderQueryResult(
                GatewayPaymentState.PAID, "TR_CAP", 29900L, "CNY", nowShanghai(), "CAPTURED");
        when(gateway.captureOrder("BO_S_CAP", "S1", "capture-BO_S_CAP")).thenReturn(capturedPaid);
        when(txService.applySyncPaidTx("BO_S_CAP", PaymentProviderType.ALIPAY, capturedPaid))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT,
                        order("BO_S_CAP", BillingOrderStatus.PAID), null, null));
        when(txService.markFulfilledTx("BO_S_CAP", 0L, null)).thenReturn(order("BO_S_CAP", BillingOrderStatus.FULFILLED));
        assertEquals("FULFILLED", syncService.syncOrder(actor, "BO_S_CAP").getStatus());

        // 3. cancelOrder：已取消幂等返回 / 非 PENDING 拒绝 / 首次查单已支付 / 关单失败且二次查单仍 PENDING 抛 500
        BillingOrderDO alreadyCanceled = order("BO_C_DONE", BillingOrderStatus.CANCELED);
        when(orderMapper.selectByOrderNoAndTenant("BO_C_DONE", 100L)).thenReturn(alreadyCanceled);
        assertEquals("CANCELED", syncService.cancelOrder(actor, "BO_C_DONE").getStatus());

        when(orderMapper.selectByOrderNoAndTenant("BO_C_BAD", 100L))
                .thenReturn(order("BO_C_BAD", BillingOrderStatus.FULFILLED));
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_STATE_INVALID.code(),
                assertThrows(ClientException.class, () -> syncService.cancelOrder(actor, "BO_C_BAD")).getErrorCode());

        BillingOrderDO firstPaid = order("BO_C_PAID", BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNoAndTenant("BO_C_PAID", 100L)).thenReturn(firstPaid);
        GatewayOrderQueryResult paidCheck = new GatewayOrderQueryResult(
                GatewayPaymentState.PAID, "TR_CP", 29900L, "CNY", nowShanghai(), "PAID");
        when(gateway.queryOrder("BO_C_PAID", "S1", null)).thenReturn(paidCheck);
        when(txService.applySyncPaidTx("BO_C_PAID", PaymentProviderType.ALIPAY, paidCheck))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT,
                        order("BO_C_PAID", BillingOrderStatus.PAID), null, null));
        when(txService.markFulfilledTx("BO_C_PAID", 0L, null)).thenReturn(order("BO_C_PAID", BillingOrderStatus.FULFILLED));
        assertEquals("FULFILLED", syncService.cancelOrder(actor, "BO_C_PAID").getStatus());

        BillingOrderDO closeFailPending = order("BO_C_FAIL", BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNoAndTenant("BO_C_FAIL", 100L)).thenReturn(closeFailPending);
        when(gateway.queryOrder("BO_C_FAIL", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.PENDING, null, null, null, null, "WAIT"));
        when(gateway.closeOrder("BO_C_FAIL", "S1")).thenReturn(GatewayCloseOutcome.FAILED);
        assertThrows(ServerException.class, () -> syncService.cancelOrder(actor, "BO_C_FAIL"));

        // 4. compensateOrder：INIT 未建单置 FAILED、未过期 PENDING 跳过、已过期 PENDING 关单置 EXPIRED、终态跳过
        syncService.compensateOrder(null);
        syncService.compensateOrder(order("BO_COMP_TERM", BillingOrderStatus.FULFILLED));

        BillingOrderDO initMissing = order("BO_COMP_INIT", BillingOrderStatus.INIT);
        when(gateway.queryOrder("BO_COMP_INIT", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.NOT_FOUND, null, null, null, null, "404"));
        when(txService.markClosedWithResultTx("BO_COMP_INIT", BillingOrderStatus.INIT, 0L,
                BillingOrderStatus.FAILED, "INIT_NOT_FOUND_ON_PROVIDER", null))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(order("BO_COMP_INIT", BillingOrderStatus.FAILED), true));
        syncService.compensateOrder(initMissing);
        verify(txService).markClosedWithResultTx("BO_COMP_INIT", BillingOrderStatus.INIT, 0L,
                BillingOrderStatus.FAILED, "INIT_NOT_FOUND_ON_PROVIDER", null);

        BillingOrderDO unexpiredPending = order("BO_COMP_UNEXP", BillingOrderStatus.PENDING);
        syncService.compensateOrder(unexpiredPending);
        verify(gateway, never()).queryOrder(eq("BO_COMP_UNEXP"), any(), any());

        BillingOrderDO expiredPending = order("BO_COMP_EXP", BillingOrderStatus.PENDING);
        expiredPending.setExpiresAt(nowShanghai().minusMinutes(5));
        when(gateway.queryOrder("BO_COMP_EXP", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.PENDING, null, null, null, null, "WAIT"));
        when(gateway.closeOrder("BO_COMP_EXP", "S1")).thenReturn(GatewayCloseOutcome.NOT_FOUND_ON_PROVIDER);
        when(txService.markClosedWithResultTx(eq("BO_COMP_EXP"), eq(BillingOrderStatus.PENDING), eq(0L),
                eq(BillingOrderStatus.EXPIRED), eq("ORDER_EXPIRED"), any()))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(order("BO_COMP_EXP", BillingOrderStatus.EXPIRED), true));
        syncService.compensateOrder(expiredPending);
        verify(txService).markClosedWithResultTx(eq("BO_COMP_EXP"), eq(BillingOrderStatus.PENDING), eq(0L),
                eq(BillingOrderStatus.EXPIRED), eq("ORDER_EXPIRED"), any());

        // 过期 PENDING 查单发现已支付直接走履约而不关单
        BillingOrderDO expiredPaid = order("BO_COMP_EXPP", BillingOrderStatus.PENDING);
        expiredPaid.setExpiresAt(nowShanghai().minusMinutes(5));
        when(gateway.queryOrder("BO_COMP_EXPP", "S1", null)).thenReturn(paidCheck);
        when(txService.applySyncPaidTx("BO_COMP_EXPP", PaymentProviderType.ALIPAY, paidCheck))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.ALREADY_FULFILLED,
                        order("BO_COMP_EXPP", BillingOrderStatus.FULFILLED), null, null));
        syncService.compensateOrder(expiredPaid);
        verify(txService, never()).markClosedWithResultTx(eq("BO_COMP_EXPP"), any(), anyLong(), any(), any(), any());

        // 参数非法与个人租户拦截
        assertThrows(ClientException.class, () -> syncService.syncOrder(null, "BO_1"));
        assertThrows(ClientException.class, () -> syncService.syncOrder(actor, "  "));
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(new TenantAccessPort.TenantSnapshot(
                100L, "Me", "PERSONAL", TenantPlanTier.FREE, 0L, 1L, 1, null, null, 0, 0, 0));
        assertThrows(ClientException.class, () -> syncService.syncOrder(actor, "BO_1"));
    }

    @Test
    void webhookNeedsCaptureAndJobsEdgeBranches() throws Exception {
        // 1. Webhook NEEDS_CAPTURE -> captureOrder -> fulfill & unconfigured provider
        GatewayWebhookRequest unconfigured = new GatewayWebhookRequest(
                "stripe", "{}".getBytes(StandardCharsets.UTF_8), "application/json", "UTF-8", Map.of());
        assertEquals(400, webhookService.handleWebhook(unconfigured).httpStatus());

        GatewayWebhookRequest req = new GatewayWebhookRequest(
                "alipay", "sign=ok".getBytes(StandardCharsets.UTF_8),
                "application/x-www-form-urlencoded", "UTF-8", Map.of());
        GatewayWebhookEvent capEvt = new GatewayWebhookEvent(
                "notify-cap", "APPROVED", GatewayWebhookAction.APPROVED_READY_TO_CAPTURE,
                "BO_CAP", "S1", null, null, null, null, "{}");
        doReturn(capEvt).when(gateway).parseAndVerifyWebhook(req);
        BillingOrderDO active = order("BO_CAP", BillingOrderStatus.PENDING);
        when(txService.recordWebhookAndApplyTx(eq(PaymentProviderType.ALIPAY), eq(capEvt), anyString()))
                .thenReturn(BillingOrderTxService.WebhookTxResult.needsCapture(9L, active));
        GatewayOrderQueryResult captured = new GatewayOrderQueryResult(
                GatewayPaymentState.PAID, "TR_CAP_1", 29900L, "CNY", nowShanghai(), "OK");
        when(gateway.captureOrder("BO_CAP", "S1", "capture-BO_CAP")).thenReturn(captured);
        when(txService.applySyncPaidTx("BO_CAP", PaymentProviderType.ALIPAY, captured))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED,
                        order("BO_CAP", BillingOrderStatus.REFUNDING), 701L, "LATE_PAID"));

        assertEquals(200, webhookService.handleWebhook(req).httpStatus());
        verify(refundCoordinator).executeRefundIfEnabled(701L);

        // 2. CompensationJob：关闭开关、锁异常、高重试告警、probe 失败退避、解锁异常不逃逸
        BillingProperties compProps = new BillingProperties();
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        BillingOrderCompensationJob compJob = new BillingOrderCompensationJob(
                compProps, orderMapper, refundMapper, syncService, refundCoordinator, txService,
                redisson, new SimpleMeterRegistry());

        compProps.getCompensation().setEnabled(false);
        compJob.runCompensationCycle();
        verify(redisson, never()).getLock(anyString());
        compProps.getCompensation().setEnabled(true);

        doThrow(new RuntimeException("redis down")).when(lock).tryLock(0L, java.util.concurrent.TimeUnit.SECONDS);
        compJob.runCompensationCycle();
        verify(lock, never()).unlock();

        doReturn(true).when(lock).tryLock(0L, java.util.concurrent.TimeUnit.SECONDS);
        doThrow(new RuntimeException("unlock err")).when(lock).unlock();
        BillingOrderDO highRetry = order("BO_HI", BillingOrderStatus.PAID);
        highRetry.setRetryCount(5);
        BillingOrderDO probeErr = order("BO_PE", BillingOrderStatus.CANCELED);
        when(orderMapper.selectDueForCompensation(eq("PAID"), any(), anyInt())).thenReturn(List.of(highRetry));
        when(refundMapper.selectDueForRetry(anyString(), any(), anyInt())).thenReturn(List.of());
        when(orderMapper.selectDueForCompensation(eq("INIT"), any(), anyInt())).thenReturn(List.of());
        when(orderMapper.selectDueForCompensation(eq("PENDING"), any(), anyInt())).thenReturn(List.of());
        when(orderMapper.selectDueForCompensation(eq("CANCELED"), any(), eq(5))).thenReturn(List.of(probeErr));
        when(orderMapper.selectDueForCompensation(eq("EXPIRED"), any(), eq(5))).thenReturn(List.of());
        when(fulfillmentPort.fulfillPaidOrder(any())).thenThrow(new ServerException("db err"));
        when(gateway.queryOrder("BO_PE", "S1", null)).thenThrow(new ServerException("net err"));
        compJob.runCompensationCycle();
        verify(txService).scheduleNextRetryTx("BO_HI", BillingOrderStatus.PAID, 0L, 5);
        verify(txService).advancePostCloseProbeTx(probeErr, true);

        // 3. CleanupJob：锁异常、清理异常与解锁异常均不抛出
        BillingWebhookEventMapper cleanupMapper = mock(BillingWebhookEventMapper.class);
        BillingWebhookCleanupJob cleanupJob = new BillingWebhookCleanupJob(compProps, cleanupMapper, redisson);
        doThrow(new RuntimeException("redis err")).when(lock).tryLock(0L, java.util.concurrent.TimeUnit.SECONDS);
        cleanupJob.cleanupExpiredEvents();
        doReturn(true).when(lock).tryLock(0L, java.util.concurrent.TimeUnit.SECONDS);
        when(cleanupMapper.selectExpiredIdsByStatus(anyString(), any(), anyInt()))
                .thenThrow(new RuntimeException("sql err"));
        cleanupJob.cleanupExpiredEvents();
    }

    @Test
    void syncServiceCoversRemainingCompensationProbeAndExpiryErrorBranches() {
        UserContext actor = new UserContext().setUserId(1L).setCurrentTenantId(100L).setRole("SUPER_ADMIN");
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(new TenantAccessPort.TenantSnapshot(
                100L, "Team", "TEAM", TenantPlanTier.FREE, 0L, 1L, 1, null, null, 0, 0, 0));

        // 1. requireOwnedOrder 订单不存在；isWithinClosedManualSyncWindow 缺时间戳也允许探查
        when(orderMapper.selectByOrderNoAndTenant("BO_404", 100L)).thenReturn(null);
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND.code(),
                assertThrows(ClientException.class, () -> syncService.syncOrder(actor, "BO_404")).getErrorCode());

        BillingOrderDO closedNoTs = order("BO_NO_TS", BillingOrderStatus.CANCELED);
        closedNoTs.setCreateTime(null);
        closedNoTs.setExpiresAt(null);
        when(orderMapper.selectByOrderNoAndTenant("BO_NO_TS", 100L)).thenReturn(closedNoTs);
        when(gateway.queryOrder("BO_NO_TS", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.CLOSED, null, null, null, null, "CLOSED"));
        assertEquals("CANCELED", syncService.syncOrder(actor, "BO_NO_TS").getStatus());

        // 2. compensateOrder(PAID) 触发履约；probeClosedOrderForLatePayment(null / non-closed) 直接返回
        BillingOrderDO paidComp = order("BO_COMP_PAID", BillingOrderStatus.PAID);
        when(fulfillmentPort.fulfillPaidOrder(any())).thenReturn(TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.FREE, TenantPlanTier.STANDARD, 1L, nowShanghai().plusMonths(1)));
        when(txService.markFulfilledTx("BO_COMP_PAID", 0L, null)).thenReturn(order("BO_COMP_PAID", BillingOrderStatus.FULFILLED));
        syncService.compensateOrder(paidComp);
        verify(txService).markFulfilledTx("BO_COMP_PAID", 0L, null);

        org.junit.jupiter.api.Assertions.assertNull(syncService.probeClosedOrderForLatePayment(null, true));
        BillingOrderDO pendingOrder = order("BO_NOT_CLS", BillingOrderStatus.PENDING);
        assertEquals(pendingOrder, syncService.probeClosedOrderForLatePayment(pendingOrder, true));

        // 3. queryAndReconcileOrder：APPROVED_READY_TO_CAPTURE 但已过期不捕获；PENDING 保持查库返回
        BillingOrderDO expiredApproved = order("BO_EXP_APP", BillingOrderStatus.PENDING);
        expiredApproved.setExpiresAt(nowShanghai().minusMinutes(5));
        when(orderMapper.selectByOrderNoAndTenant("BO_EXP_APP", 100L)).thenReturn(expiredApproved);
        when(gateway.queryOrder("BO_EXP_APP", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.APPROVED_READY_TO_CAPTURE, null, null, null, null, "APP"));
        assertEquals("PENDING", syncService.syncOrder(actor, "BO_EXP_APP").getStatus());
        verify(gateway, never()).captureOrder(eq("BO_EXP_APP"), any(), any());

        BillingOrderDO stillPending = order("BO_STILL_P", BillingOrderStatus.PENDING);
        when(orderMapper.selectByOrderNoAndTenant("BO_STILL_P", 100L)).thenReturn(stillPending);
        when(gateway.queryOrder("BO_STILL_P", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.PENDING, null, null, null, null, "WAIT"));
        when(orderMapper.selectByOrderNo("BO_STILL_P")).thenReturn(stillPending);
        assertEquals("PENDING", syncService.syncOrder(actor, "BO_STILL_P").getStatus());

        // 4. expirePendingOrder：closeOrder 失败后二次查单命中 PAID（走结算）或仍 PENDING（抛 ServerException）；NOT_FOUND 安排过期后补探
        BillingOrderDO expCloseFailPaid = order("BO_EX_PAID", BillingOrderStatus.PENDING);
        expCloseFailPaid.setExpiresAt(nowShanghai().minusSeconds(10));
        when(gateway.queryOrder("BO_EX_PAID", "S1", null)).thenReturn(
                new GatewayOrderQueryResult(GatewayPaymentState.PENDING, null, null, null, null, "WAIT"),
                new GatewayOrderQueryResult(GatewayPaymentState.PAID, "TR_EX", 29900L, "CNY", nowShanghai(), "PAID"));
        when(gateway.closeOrder("BO_EX_PAID", "S1")).thenReturn(GatewayCloseOutcome.FAILED);
        when(txService.applySyncPaidTx(eq("BO_EX_PAID"), eq(PaymentProviderType.ALIPAY), any()))
                .thenReturn(new BillingOrderTxService.PaymentApplyResult(
                        BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT,
                        order("BO_EX_PAID", BillingOrderStatus.PAID), null, null));
        when(txService.markFulfilledTx("BO_EX_PAID", 0L, null)).thenReturn(order("BO_EX_PAID", BillingOrderStatus.FULFILLED));
        syncService.compensateOrder(expCloseFailPaid);
        verify(txService).markFulfilledTx("BO_EX_PAID", 0L, null);

        BillingOrderDO expCloseFailStill = order("BO_EX_FAIL", BillingOrderStatus.PENDING);
        expCloseFailStill.setExpiresAt(nowShanghai().minusSeconds(10));
        when(gateway.queryOrder("BO_EX_FAIL", "S1", null)).thenReturn(
                new GatewayOrderQueryResult(GatewayPaymentState.PENDING, null, null, null, null, "WAIT"),
                new GatewayOrderQueryResult(GatewayPaymentState.PENDING, null, null, null, null, "WAIT"));
        when(gateway.closeOrder("BO_EX_FAIL", "S1")).thenReturn(GatewayCloseOutcome.FAILED);
        assertThrows(ServerException.class, () -> syncService.compensateOrder(expCloseFailStill));

        BillingOrderDO expNotFoundProbe = order("BO_EX_NF", BillingOrderStatus.PENDING);
        expNotFoundProbe.setExpiresAt(nowShanghai().minusSeconds(5));
        when(gateway.queryOrder("BO_EX_NF", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.NOT_FOUND, null, null, null, null, "NF"));
        when(txService.markClosedWithResultTx(eq("BO_EX_NF"), eq(BillingOrderStatus.PENDING), eq(0L),
                eq(BillingOrderStatus.EXPIRED), eq("ORDER_EXPIRED"), org.mockito.ArgumentMatchers.notNull()))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(order("BO_EX_NF", BillingOrderStatus.EXPIRED), true));
        syncService.compensateOrder(expNotFoundProbe);
        verify(txService).markClosedWithResultTx(eq("BO_EX_NF"), eq(BillingOrderStatus.PENDING), eq(0L),
                eq(BillingOrderStatus.EXPIRED), eq("ORDER_EXPIRED"), org.mockito.ArgumentMatchers.notNull());

        // 4.5 B-09：markClosedWithResultTx 返回 transitioned=false（并发 CAS 已被他人关闭或已付）时绝不重复触发订阅失败/解约通知
        BillingSubscriptionTxService subTxMock = mock(BillingSubscriptionTxService.class);
        BillingRemoteUnbindExecutor unbindMock = mock(BillingRemoteUnbindExecutor.class);
        BillingSubscriptionRenewalExecutor renewalMock = mock(BillingSubscriptionRenewalExecutor.class);
        BillingSyncService subAwareSync = new BillingSyncService(
                orderMapper, refundMapper, txService, coordinator, refundCoordinator,
                new BillingGatewayRegistry(List.of(gateway)), properties, tenantAccess, redisTemplate,
                new SimpleMeterRegistry(), subTxMock, renewalMock, unbindMock);
        BillingOrderDO racedCycleOrder = order("BO_CYC_RACE", BillingOrderStatus.INIT);
        racedCycleOrder.setOrderSource("AUTO_RENEW_CYCLE");
        racedCycleOrder.setSubscriptionNo("SUB_CYC_RACE");
        when(gateway.queryOrder("BO_CYC_RACE", "S1", null))
                .thenReturn(new GatewayOrderQueryResult(GatewayPaymentState.CLOSED, null, null, null, null, "CLOSED"));
        when(txService.markClosedWithResultTx("BO_CYC_RACE", BillingOrderStatus.INIT, 0L,
                BillingOrderStatus.FAILED, "PROVIDER_CLOSED", null))
                .thenReturn(new BillingOrderTxService.MarkClosedResult(order("BO_CYC_RACE", BillingOrderStatus.FAILED), false));
        subAwareSync.compensateOrder(racedCycleOrder);
        verify(renewalMock, never()).onAlipayCycleFailureConfirmed(anyString(), any(), any());
        verify(subTxMock, never()).markSignFailedIfPendingTx(anyString(), any());

        // 5. 结算渠道未配置时：cancelOrder 抛 ClientException；probeClosedOrderForLatePayment(fromJob=true/false)；query/expire 抛 ServerException
        when(gateway.isSettlementConfigured()).thenReturn(false);
        BillingOrderDO noGwPending = order("BO_NOGW_P", BillingOrderStatus.PENDING);
        noGwPending.setExpiresAt(nowShanghai().minusSeconds(5));
        when(orderMapper.selectByOrderNoAndTenant("BO_NOGW_P", 100L)).thenReturn(noGwPending);
        assertEquals(BillingErrorCodeEnum.BILLING_PROVIDER_UNAVAILABLE.code(),
                assertThrows(ClientException.class, () -> syncService.cancelOrder(actor, "BO_NOGW_P")).getErrorCode());
        assertThrows(ServerException.class, () -> syncService.syncOrder(actor, "BO_NOGW_P"));
        assertThrows(ServerException.class, () -> syncService.compensateOrder(noGwPending));

        BillingOrderDO noGwClosed = order("BO_NOGW_C", BillingOrderStatus.CANCELED);
        assertEquals(noGwClosed, syncService.probeClosedOrderForLatePayment(noGwClosed, false));
        assertThrows(ServerException.class, () -> syncService.probeClosedOrderForLatePayment(noGwClosed, true));
        when(gateway.isSettlementConfigured()).thenReturn(true);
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
