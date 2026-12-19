package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingRefundStatus;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundResult;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanRefundBarrierResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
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

class BillingRefundCoordinatorTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private BillingProperties properties;
    private BillingRefundMapper refundMapper;
    private BillingOrderMapper orderMapper;
    private BillingRefundTxService refundTxService;
    private PaymentGateway gateway;
    private TenantPlanFulfillmentPort fulfillmentPort;
    private RedissonClient redissonClient;
    private BillingRefundCoordinator coordinator;

    @BeforeEach
    void setUp() throws Exception {
        properties = new BillingProperties();
        properties.getAutoRefund().setEnabled(true);
        properties.getAutoRefund().setMaxAttempts(8);
        properties.getAutoRefund().setProcessingLeaseSeconds(60L);

        refundMapper = mock(BillingRefundMapper.class);
        orderMapper = mock(BillingOrderMapper.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        refundTxService = new BillingRefundTxService(refundMapper, orderMapper, properties, meterRegistry);

        gateway = mock(PaymentGateway.class);
        when(gateway.provider()).thenReturn(PaymentProviderType.ALIPAY);
        when(gateway.currency()).thenReturn(BillingCurrency.CNY);
        when(gateway.checkoutType()).thenReturn(CheckoutType.REDIRECT_URL);
        when(gateway.isSettlementConfigured()).thenReturn(true);

        fulfillmentPort = mock(TenantPlanFulfillmentPort.class);
        redissonClient = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(0L, TimeUnit.SECONDS)).thenReturn(true);

        coordinator = new BillingRefundCoordinator(
                properties, refundMapper, orderMapper, refundTxService,
                new BillingGatewayRegistry(List.of(gateway)), fulfillmentPort, redissonClient);
    }

    @Test
    void firstSendReservesBarrierAndRefundsSuccessfully() {
        BillingRefundDO pending = sampleRefund(1L, "BR_1", "BO_1", BillingRefundStatus.PENDING, 0, 0L);
        BillingRefundDO claimed = sampleRefund(1L, "BR_1", "BO_1", BillingRefundStatus.PROCESSING, 1, 1L);
        BillingRefundDO done = sampleRefund(1L, "BR_1", "BO_1", BillingRefundStatus.SUCCEEDED, 1, 2L);
        when(refundMapper.selectByRefundId(1L)).thenReturn(pending, claimed, done);
        when(refundMapper.casClaimPending(eq(1L), eq(0L), any())).thenReturn(1);
        when(orderMapper.selectByOrderNo("BO_1")).thenReturn(sampleOrder("BO_1", BillingOrderStatus.REFUNDING));
        when(fulfillmentPort.reserveRefundBarrier(any()))
                .thenReturn(TenantPlanRefundBarrierResult.BARRIER_RESERVED);
        when(gateway.refundOrder(any()))
                .thenReturn(GatewayRefundResult.succeeded("SET_1", nowShanghai()));
        when(refundMapper.casMarkSucceeded(eq(1L), eq(1L), eq("SET_1"), any())).thenReturn(1);

        coordinator.executeRefundIfEnabled(1L);

        ArgumentCaptor<GatewayRefundCommand> cmdCaptor = ArgumentCaptor.forClass(GatewayRefundCommand.class);
        verify(gateway).refundOrder(cmdCaptor.capture());
        assertEquals("BR_1", cmdCaptor.getValue().refundNo());
        assertEquals(29900L, cmdCaptor.getValue().refundAmountMinor());
        verify(gateway, never()).queryRefund(any());
        verify(orderMapper).casMarkRefunded("BO_1");
        RLock lock = redissonClient.getLock("any");
        verify(lock).unlock();
        verify(lock, never()).isHeldByCurrentThread();
    }

    @Test
    void blocksRefundHardWhenBarrierDetectsAlreadyFulfilled() {
        BillingRefundDO pending = sampleRefund(2L, "BR_2", "BO_2", BillingRefundStatus.PENDING, 0, 0L);
        BillingRefundDO claimed = sampleRefund(2L, "BR_2", "BO_2", BillingRefundStatus.PROCESSING, 1, 1L);
        BillingRefundDO manual = sampleRefund(2L, "BR_2", "BO_2", BillingRefundStatus.MANUAL_REQUIRED, 1, 2L);
        when(refundMapper.selectByRefundId(2L)).thenReturn(pending, claimed, manual);
        when(refundMapper.casClaimPending(eq(2L), eq(0L), any())).thenReturn(1);
        when(orderMapper.selectByOrderNo("BO_2")).thenReturn(sampleOrder("BO_2", BillingOrderStatus.REFUNDING));
        when(fulfillmentPort.reserveRefundBarrier(any()))
                .thenReturn(TenantPlanRefundBarrierResult.ALREADY_FULFILLED);
        when(refundMapper.casMarkManualRequired(eq(2L), eq(1L), eq("ORDER_ALREADY_FULFILLED"), any())).thenReturn(1);

        coordinator.executeRefundIfEnabled(2L);

        verify(gateway, never()).refundOrder(any());
        verify(gateway, never()).queryRefund(any());
        verify(orderMapper).casMarkRefundRequiredFromRefunding("BO_2", "ORDER_ALREADY_FULFILLED");
    }

    @Test
    void retryAlwaysQueriesFirstAndSkipsResendWhenAlreadySucceededOrResendsSameRefundNo() {
        // 1. 过期 PROCESSING 抢占后先查 queryRefund 发现渠道已退成功 -> 直接完结不重发 refundOrder
        BillingRefundDO expired = sampleRefund(3L, "BR_3", "BO_3", BillingRefundStatus.PROCESSING, 1, 1L);
        expired.setNextRetryAt(nowShanghai().minusSeconds(5));
        BillingRefundDO reclaimed = sampleRefund(3L, "BR_3", "BO_3", BillingRefundStatus.PROCESSING, 2, 2L);
        BillingRefundDO succeeded = sampleRefund(3L, "BR_3", "BO_3", BillingRefundStatus.SUCCEEDED, 2, 3L);
        when(refundMapper.selectByRefundId(3L)).thenReturn(expired, reclaimed, succeeded);
        when(refundMapper.casClaimExpiredProcessing(eq(3L), eq(1L), any(), any())).thenReturn(1);
        when(orderMapper.selectByOrderNo("BO_3")).thenReturn(sampleOrder("BO_3", BillingOrderStatus.REFUNDING));
        when(fulfillmentPort.reserveRefundBarrier(any()))
                .thenReturn(TenantPlanRefundBarrierResult.BARRIER_RESERVED);
        when(gateway.queryRefund(any())).thenReturn(GatewayRefundResult.succeeded("SET_3", nowShanghai()));
        when(refundMapper.casMarkSucceeded(eq(3L), eq(2L), eq("SET_3"), any())).thenReturn(1);

        coordinator.executeRefundIfEnabled(3L);

        verify(gateway).queryRefund(any());
        verify(gateway, never()).refundOrder(any());
        verify(orderMapper).casMarkRefunded("BO_3");

        // 2. queryRefund 返回 NOT_FOUND 时复用相同 refundNo 重发，且网络超时异常在内部消化并排指数退避
        BillingRefundDO expired2 = sampleRefund(4L, "BR_4", "BO_4", BillingRefundStatus.PROCESSING, 1, 1L);
        expired2.setNextRetryAt(nowShanghai().minusSeconds(5));
        BillingRefundDO reclaimed2 = sampleRefund(4L, "BR_4", "BO_4", BillingRefundStatus.PROCESSING, 2, 2L);
        when(refundMapper.selectByRefundId(4L)).thenReturn(expired2, reclaimed2, reclaimed2, reclaimed2);
        when(refundMapper.casClaimExpiredProcessing(eq(4L), eq(1L), any(), any())).thenReturn(1);
        when(orderMapper.selectByOrderNo("BO_4")).thenReturn(sampleOrder("BO_4", BillingOrderStatus.REFUNDING));
        doReturn(GatewayRefundResult.notFound()).when(gateway).queryRefund(any());
        doThrow(new ServerException("timeout")).when(gateway).refundOrder(any());
        when(refundMapper.casScheduleRetry(eq(4L), eq(2L), isNull(), eq("GATEWAY_RETRYABLE_ERROR"), any(), any()))
                .thenReturn(1);

        coordinator.executeRefundIfEnabled(4L);

        verify(gateway).refundOrder(any());
        verify(refundMapper).casScheduleRetry(
                eq(4L), eq(2L), isNull(), eq("GATEWAY_RETRYABLE_ERROR"), any(), any());
    }

    @Test
    void respectsKillSwitchExhaustionLimitAndReadOnlySyncWithinActiveLease() {
        // 1. 总开关关闭不调用任何网关
        properties.getAutoRefund().setEnabled(false);
        coordinator.executeRefundIfEnabled(10L);
        verify(refundMapper, never()).selectByRefundId(10L);
        properties.getAutoRefund().setEnabled(true);

        // 2. 达到最大重试上限时 TX-R1 直接熔断为 MANUAL_REQUIRED，不发外呼
        BillingRefundDO maxed = sampleRefund(5L, "BR_5", "BO_5", BillingRefundStatus.PROCESSING, 8, 8L);
        when(refundMapper.selectByRefundId(5L)).thenReturn(maxed, maxed);
        when(refundMapper.casMarkManualRequired(eq(5L), eq(8L), eq("RETRY_EXHAUSTED"), any())).thenReturn(1);
        coordinator.executeRefundIfEnabled(5L);
        verify(gateway, never()).queryRefund(any());
        verify(gateway, never()).refundOrder(any());
        verify(orderMapper).casMarkRefundRequiredFromRefunding("BO_5", "RETRY_EXHAUSTED");

        // 3. 手动 /sync 遇未到期 60s 租约 PROCESSING 时仅做只读 queryRefund，绝不递增 retry_count 或重发 refundOrder
        BillingRefundDO inLease = sampleRefund(6L, "BR_6", "BO_6", BillingRefundStatus.PROCESSING, 1, 1L);
        inLease.setNextRetryAt(nowShanghai().plusSeconds(45));
        when(refundMapper.selectByRefundId(6L)).thenReturn(inLease);
        doReturn(GatewayRefundResult.processing("re_6", "pending")).when(gateway).queryRefund(any());

        coordinator.syncOrExecuteRefund(6L);

        verify(gateway).queryRefund(any());
        verify(gateway, never()).refundOrder(any());
        verify(refundMapper, never()).casClaimExpiredProcessing(anyLong(), anyLong(), any(), any());
    }

    @Test
    void coversBarrierErrorFulfilledOrderBlockAllGatewayOutcomesSyncProbeAndLockDegradation() throws Exception {
        // 1. 订单已 FULFILLED 硬阻断自动退款
        BillingRefundDO pending = sampleRefund(11L, "BR_11", "BO_11", BillingRefundStatus.PENDING, 0, 0L);
        BillingRefundDO claimed = sampleRefund(11L, "BR_11", "BO_11", BillingRefundStatus.PROCESSING, 1, 1L);
        BillingRefundDO manual = sampleRefund(11L, "BR_11", "BO_11", BillingRefundStatus.MANUAL_REQUIRED, 1, 2L);
        when(refundMapper.selectByRefundId(11L)).thenReturn(pending, claimed, manual);
        when(refundMapper.casClaimPending(eq(11L), eq(0L), any())).thenReturn(1);
        when(orderMapper.selectByOrderNo("BO_11")).thenReturn(sampleOrder("BO_11", BillingOrderStatus.FULFILLED));
        when(refundMapper.casMarkManualRequired(eq(11L), eq(1L), eq("ORDER_ALREADY_FULFILLED"), any())).thenReturn(1);

        coordinator.executeRefundIfEnabled(11L);
        verify(fulfillmentPort, never()).reserveRefundBarrier(any());
        verify(orderMapper).casMarkRefundRequiredFromRefunding("BO_11", "ORDER_ALREADY_FULFILLED");

        // 2. 屏障瞬时异常转退避
        BillingRefundDO p12 = sampleRefund(12L, "BR_12", "BO_12", BillingRefundStatus.PENDING, 0, 0L);
        BillingRefundDO c12 = sampleRefund(12L, "BR_12", "BO_12", BillingRefundStatus.PROCESSING, 1, 1L);
        when(refundMapper.selectByRefundId(12L)).thenReturn(p12, c12, c12, c12);
        when(refundMapper.casClaimPending(eq(12L), eq(0L), any())).thenReturn(1);
        when(orderMapper.selectByOrderNo("BO_12")).thenReturn(sampleOrder("BO_12", BillingOrderStatus.REFUNDING));
        when(fulfillmentPort.reserveRefundBarrier(any())).thenThrow(new RuntimeException("db lock timeout"));
        when(refundMapper.casScheduleRetry(eq(12L), eq(1L), isNull(), eq("BARRIER_TRANSIENT_ERROR"), any(), any()))
                .thenReturn(1);

        coordinator.executeRefundIfEnabled(12L);
        verify(refundMapper).casScheduleRetry(
                eq(12L), eq(1L), isNull(), eq("BARRIER_TRANSIENT_ERROR"), any(), any());

        // 3. 网关未配置 / 返回 null / 返回 PROCESSING / 返回 FAILED_TERMINAL
        BillingRefundDO p13 = sampleRefund(13L, "BR_13", "BO_13", BillingRefundStatus.PENDING, 0, 0L);
        BillingRefundDO c13 = sampleRefund(13L, "BR_13", "BO_13", BillingRefundStatus.PROCESSING, 1, 1L);
        c13.setProvider("STRIPE");
        when(refundMapper.selectByRefundId(13L)).thenReturn(p13, c13, c13, c13);
        when(refundMapper.casClaimPending(eq(13L), eq(0L), any())).thenReturn(1);
        when(orderMapper.selectByOrderNo("BO_13")).thenReturn(sampleOrder("BO_13", BillingOrderStatus.REFUNDING));
        doReturn(TenantPlanRefundBarrierResult.BARRIER_RESERVED).when(fulfillmentPort).reserveRefundBarrier(any());
        when(refundMapper.casScheduleRetry(eq(13L), eq(1L), isNull(), eq("PROVIDER_NOT_CONFIGURED"), any(), any()))
                .thenReturn(1);
        coordinator.executeRefundIfEnabled(13L);
        verify(refundMapper).casScheduleRetry(
                eq(13L), eq(1L), isNull(), eq("PROVIDER_NOT_CONFIGURED"), any(), any());

        BillingRefundDO p14 = sampleRefund(14L, "BR_14", "BO_14", BillingRefundStatus.PENDING, 0, 0L);
        BillingRefundDO c14 = sampleRefund(14L, "BR_14", "BO_14", BillingRefundStatus.PROCESSING, 1, 1L);
        when(refundMapper.selectByRefundId(14L)).thenReturn(p14, c14, c14, c14);
        when(refundMapper.casClaimPending(eq(14L), eq(0L), any())).thenReturn(1);
        when(orderMapper.selectByOrderNo("BO_14")).thenReturn(sampleOrder("BO_14", BillingOrderStatus.REFUNDING));
        doReturn(null).when(gateway).refundOrder(any());
        when(refundMapper.casScheduleRetry(eq(14L), eq(1L), isNull(), eq("EMPTY_GATEWAY_RESULT"), any(), any()))
                .thenReturn(1);
        coordinator.executeRefundIfEnabled(14L);
        verify(refundMapper).casScheduleRetry(
                eq(14L), eq(1L), isNull(), eq("EMPTY_GATEWAY_RESULT"), any(), any());

        BillingRefundDO p15 = sampleRefund(15L, "BR_15", "BO_15", BillingRefundStatus.PENDING, 0, 0L);
        BillingRefundDO c15 = sampleRefund(15L, "BR_15", "BO_15", BillingRefundStatus.PROCESSING, 1, 1L);
        when(refundMapper.selectByRefundId(15L)).thenReturn(p15, c15, c15, c15);
        when(refundMapper.casClaimPending(eq(15L), eq(0L), any())).thenReturn(1);
        when(orderMapper.selectByOrderNo("BO_15")).thenReturn(sampleOrder("BO_15", BillingOrderStatus.REFUNDING));
        doReturn(GatewayRefundResult.failedTerminal("INSUFFICIENT_BALANCE", "余额不足")).when(gateway).refundOrder(any());
        when(refundMapper.casMarkManualRequired(eq(15L), eq(1L), eq("INSUFFICIENT_BALANCE"), any())).thenReturn(1);
        coordinator.executeRefundIfEnabled(15L);
        verify(orderMapper).casMarkRefundRequiredFromRefunding("BO_15", "INSUFFICIENT_BALANCE");

        // 4. syncOrExecuteRefund：租约内只读探测 SUCCEEDED / FAILED_TERMINAL、非活跃状态跳过、锁竞争/降级
        BillingRefundDO inLeaseOk = sampleRefund(16L, "BR_16", "BO_16", BillingRefundStatus.PROCESSING, 1, 1L);
        inLeaseOk.setNextRetryAt(nowShanghai().plusSeconds(45));
        when(refundMapper.selectByRefundId(16L)).thenReturn(inLeaseOk, inLeaseOk);
        doReturn(GatewayRefundResult.succeeded("SET_16", nowShanghai())).when(gateway).queryRefund(any());
        when(refundMapper.casMarkSucceeded(eq(16L), eq(1L), eq("SET_16"), any())).thenReturn(1);
        coordinator.syncOrExecuteRefund(16L);
        verify(orderMapper).casMarkRefunded("BO_16");

        BillingRefundDO inLeaseFail = sampleRefund(17L, "BR_17", "BO_17", BillingRefundStatus.PROCESSING, 1, 1L);
        inLeaseFail.setNextRetryAt(nowShanghai().plusSeconds(45));
        when(refundMapper.selectByRefundId(17L)).thenReturn(inLeaseFail, inLeaseFail);
        doReturn(GatewayRefundResult.failedTerminal("CARD_CLOSED", "卡已注销")).when(gateway).queryRefund(any());
        when(refundMapper.casMarkManualRequired(eq(17L), eq(1L), eq("CARD_CLOSED"), any())).thenReturn(1);
        coordinator.syncOrExecuteRefund(17L);
        verify(orderMapper).casMarkRefundRequiredFromRefunding("BO_17", "CARD_CLOSED");

        // 终态直接跳过；锁获取返回 false 跳过；Redis 故障降级直走 DB 乐观锁
        BillingRefundDO terminal = sampleRefund(18L, "BR_18", "BO_18", BillingRefundStatus.SUCCEEDED, 1, 2L);
        when(refundMapper.selectByRefundId(18L)).thenReturn(terminal);
        coordinator.syncOrExecuteRefund(18L);

        RLock busyLock = mock(RLock.class);
        when(busyLock.tryLock(0L, TimeUnit.SECONDS)).thenReturn(false);
        when(redissonClient.getLock(anyString())).thenReturn(busyLock);
        coordinator.executeRefundIfEnabled(19L);
        verify(refundMapper, never()).selectByRefundId(19L);

        when(redissonClient.getLock(anyString())).thenThrow(new RuntimeException("redis down"));
        when(refundMapper.selectByRefundId(20L)).thenReturn(null);
        coordinator.executeRefundIfEnabled(20L);
        verify(refundMapper).selectByRefundId(20L);

        // TX-R1 边界：LEASE_ACTIVE、CONTENDED、scheduleRetryOrExhaustTx 达上限转 MANUAL_REQUIRED
        BillingRefundDO activeLease = sampleRefund(21L, "BR_21", "BO_21", BillingRefundStatus.PROCESSING, 1, 1L);
        activeLease.setNextRetryAt(nowShanghai().plusSeconds(30));
        when(refundMapper.selectByRefundId(21L)).thenReturn(activeLease);
        assertEquals(BillingRefundTxService.ClaimOutcome.LEASE_ACTIVE,
                refundTxService.claimForExecutionTx(21L).outcome());

        BillingRefundDO contended = sampleRefund(22L, "BR_22", "BO_22", BillingRefundStatus.PENDING, 0, 0L);
        when(refundMapper.selectByRefundId(22L)).thenReturn(contended, contended);
        when(refundMapper.casClaimPending(eq(22L), eq(0L), any())).thenReturn(0);
        assertEquals(BillingRefundTxService.ClaimOutcome.CONTENDED,
                refundTxService.claimForExecutionTx(22L).outcome());

        BillingRefundDO exhaust = sampleRefund(23L, "BR_23", "BO_23", BillingRefundStatus.PROCESSING, 8, 8L);
        when(refundMapper.selectByRefundId(23L)).thenReturn(exhaust, exhaust);
        when(refundMapper.casMarkManualRequired(eq(23L), eq(8L), eq("RETRY_EXHAUSTED"), any())).thenReturn(1);
        refundTxService.scheduleRetryOrExhaustTx(23L, 8L, null, null, "maxed");
        verify(orderMapper).casMarkRefundRequiredFromRefunding("BO_23", "RETRY_EXHAUSTED");
    }

    private BillingRefundDO sampleRefund(Long id, String refundNo, String orderNo,
                                         BillingRefundStatus status, int retryCount, long version) {
        BillingRefundDO r = new BillingRefundDO();
        r.setId(id);
        r.setRefundNo(refundNo);
        r.setOrderNo(orderNo);
        r.setTenantId(100L);
        r.setProvider("ALIPAY");
        r.setTargetProviderTradeNo("TRADE_" + id);
        r.setCurrency("CNY");
        r.setRefundAmountMinor(29900L);
        r.setReasonCode("LATE_PAID_AFTER_CLOSED");
        r.setStatus(status.name());
        r.setRetryCount(retryCount);
        r.setVersion(version);
        return r;
    }

    private BillingOrderDO sampleOrder(String orderNo, BillingOrderStatus status) {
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
        o.setStatus(status.name());
        return o;
    }

    private static LocalDateTime nowShanghai() {
        return LocalDateTime.now(SHANGHAI);
    }
}
