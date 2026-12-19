package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentCommand;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanRefundBarrierCommand;
import com.yonagi.verse.modules.tenant.api.TenantPlanRefundBarrierResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.TenantPlanFulfillmentDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantPlanFulfillmentMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TenantPlanFulfillmentServiceTest {

    private TenantMapper tenantMapper;
    private TenantPlanFulfillmentMapper fulfillmentMapper;
    private TenantActivityRecorder activityRecorder;
    private TenantRateLimitInvalidator rateLimitInvalidator;
    private TenantPlanFulfillmentService service;

    @BeforeEach
    void setUp() {
        tenantMapper = mock(TenantMapper.class);
        fulfillmentMapper = mock(TenantPlanFulfillmentMapper.class);
        activityRecorder = mock(TenantActivityRecorder.class);
        rateLimitInvalidator = mock(TenantRateLimitInvalidator.class);
        service = new TenantPlanFulfillmentService(
                tenantMapper, fulfillmentMapper, activityRecorder, rateLimitInvalidator, new SimpleMeterRegistry());
    }

    @Test
    void computesExpireAtUsingCalendarMonthsAndYearsWithoutHardcoded365Days() {
        LocalDateTime leapBase = LocalDateTime.of(2024, 1, 31, 10, 0);
        assertEquals(LocalDateTime.of(2024, 2, 29, 10, 0),
                TenantPlanFulfillmentService.computeNextExpireAt("UPGRADE", "MONTHLY", null, leapBase));
        assertEquals(LocalDateTime.of(2025, 1, 31, 10, 0),
                TenantPlanFulfillmentService.computeNextExpireAt("UPGRADE", "YEARLY", null, leapBase));

        LocalDateTime now = LocalDateTime.of(2026, 12, 19, 12, 0);
        LocalDateTime futureExpire = LocalDateTime.of(2027, 3, 1, 0, 0);
        // 续费从未到期时间顺延；升级按 OPEN-03 从履约时刻重算。
        assertEquals(LocalDateTime.of(2027, 4, 1, 0, 0),
                TenantPlanFulfillmentService.computeNextExpireAt("RENEW", "MONTHLY", futureExpire, now));
        assertEquals(LocalDateTime.of(2027, 1, 19, 12, 0),
                TenantPlanFulfillmentService.computeNextExpireAt("UPGRADE", "MONTHLY", futureExpire, now));
        assertEquals(LocalDateTime.of(2027, 12, 19, 12, 0),
                TenantPlanFulfillmentService.computeNextExpireAt("RENEW", "YEARLY", null, now));
    }

    @Test
    void fulfillsUpgradeInsertsLedgerBeforeUpdatingTenantAndInvalidatesRateLimit() {
        TenantDO tenant = activeTeamTenant(100L, "FREE", 2L, null);
        when(tenantMapper.selectTenantForFulfillmentUpdate(100L)).thenReturn(tenant);
        when(fulfillmentMapper.selectByOrderNo("BO_UP_1")).thenReturn(null);
        when(tenantMapper.upgradePlanWithExpireAt(eq(100L), eq(2L), eq(3L), eq("STANDARD"), any(), any()))
                .thenReturn(1);

        TenantPlanFulfillmentResult result = service.fulfillPaidOrder(new TenantPlanFulfillmentCommand(
                "BO_UP_1", 100L, 10L, "UPGRADE", TenantPlanTier.STANDARD, "MONTHLY"));

        assertEquals(TenantPlanFulfillmentResult.Outcome.FULFILLED, result.outcome());
        assertEquals(TenantPlanTier.FREE, result.oldPlan());
        assertEquals(TenantPlanTier.STANDARD, result.newPlan());
        assertEquals(3L, result.planVersion());
        assertNotNull(result.planExpireAt());
        assertNull(result.conflictReason());

        InOrder order = inOrder(tenantMapper, fulfillmentMapper);
        order.verify(tenantMapper).selectTenantForFulfillmentUpdate(100L);
        order.verify(fulfillmentMapper).selectByOrderNo("BO_UP_1");
        order.verify(fulfillmentMapper).insert(any(TenantPlanFulfillmentDO.class));
        order.verify(tenantMapper).upgradePlanWithExpireAt(eq(100L), eq(2L), eq(3L), eq("STANDARD"), any(), any());
        verify(rateLimitInvalidator).invalidateTenantRpm(100L);
        verify(activityRecorder).recordToggle(eq(100L), any());
    }

    @Test
    void returnsAlreadyFulfilledEvenWhenTenantWasDisabledAfterFulfillment() {
        // 关键不变量（REV-06）：TX2 提交后若租户随后停用，补偿重试仍必须返回 ALREADY_FULFILLED 而非冲突。
        TenantDO disabledTenant = activeTeamTenant(100L, "STANDARD", 3L, LocalDateTime.of(2027, 1, 1, 0, 0));
        disabledTenant.setStatus(0);
        when(tenantMapper.selectTenantForFulfillmentUpdate(100L)).thenReturn(disabledTenant);

        TenantPlanFulfillmentDO existing = new TenantPlanFulfillmentDO();
        existing.setOrderNo("BO_DONE_1");
        existing.setFromPlanTier("FREE");
        existing.setTargetPlanTier("STANDARD");
        existing.setAppliedPlanVersion(3L);
        existing.setNewExpireAt(LocalDateTime.of(2027, 1, 1, 0, 0));
        when(fulfillmentMapper.selectByOrderNo("BO_DONE_1")).thenReturn(existing);

        TenantPlanFulfillmentResult result = service.fulfillPaidOrder(new TenantPlanFulfillmentCommand(
                "BO_DONE_1", 100L, 10L, "UPGRADE", TenantPlanTier.STANDARD, "MONTHLY"));

        assertEquals(TenantPlanFulfillmentResult.Outcome.ALREADY_FULFILLED, result.outcome());
        assertEquals(3L, result.planVersion());
        verify(tenantMapper, never()).upgradePlanWithExpireAt(anyLong(), anyLong(), anyLong(), any(), any(), any());
    }

    @Test
    void returnsPermanentConflictsWhenTenantInactiveOrPlanAlreadyHigherOrRenewMismatch() {
        TenantDO inactive = activeTeamTenant(101L, "FREE", 0L, null);
        inactive.setStatus(0);
        when(tenantMapper.selectTenantForFulfillmentUpdate(101L)).thenReturn(inactive);
        when(fulfillmentMapper.selectByOrderNo("BO_C1")).thenReturn(null);
        TenantPlanFulfillmentResult r1 = service.fulfillPaidOrder(new TenantPlanFulfillmentCommand(
                "BO_C1", 101L, 10L, "UPGRADE", TenantPlanTier.STANDARD, "MONTHLY"));
        assertEquals(TenantPlanFulfillmentResult.Outcome.PERMANENT_CONFLICT, r1.outcome());
        assertEquals("TENANT_INACTIVE", r1.conflictReason());

        TenantDO alreadyPremium = activeTeamTenant(102L, "PREMIUM", 5L, null);
        when(tenantMapper.selectTenantForFulfillmentUpdate(102L)).thenReturn(alreadyPremium);
        when(fulfillmentMapper.selectByOrderNo("BO_C2")).thenReturn(null);
        TenantPlanFulfillmentResult r2 = service.fulfillPaidOrder(new TenantPlanFulfillmentCommand(
                "BO_C2", 102L, 10L, "UPGRADE", TenantPlanTier.STANDARD, "MONTHLY"));
        assertEquals(TenantPlanFulfillmentResult.Outcome.PERMANENT_CONFLICT, r2.outcome());
        assertEquals("PLAN_ALREADY_AT_OR_ABOVE_TARGET", r2.conflictReason());

        TenantPlanFulfillmentResult r3 = service.fulfillPaidOrder(new TenantPlanFulfillmentCommand(
                "BO_C2", 102L, 10L, "RENEW", TenantPlanTier.STANDARD, "MONTHLY"));
        assertEquals(TenantPlanFulfillmentResult.Outcome.PERMANENT_CONFLICT, r3.outcome());
        assertEquals("RENEW_PLAN_MISMATCH", r3.conflictReason());
    }

    @Test
    void handlesConcurrentDuplicateLedgerInsertIdempotentlyAndSupportsRenew() {
        LocalDateTime future = LocalDateTime.now().plusMonths(2);
        TenantDO standard = activeTeamTenant(103L, "STANDARD", 4L, future);
        when(tenantMapper.selectTenantForFulfillmentUpdate(103L)).thenReturn(standard);

        TenantPlanFulfillmentDO concurrent = new TenantPlanFulfillmentDO();
        concurrent.setOrderNo("BO_DUP");
        concurrent.setFromPlanTier("STANDARD");
        concurrent.setTargetPlanTier("STANDARD");
        concurrent.setAppliedPlanVersion(5L);
        concurrent.setNewExpireAt(future.plusYears(1));
        when(fulfillmentMapper.selectByOrderNo("BO_DUP")).thenReturn(null, concurrent);
        when(fulfillmentMapper.insert(any(TenantPlanFulfillmentDO.class)))
                .thenThrow(new DuplicateKeyException("uk_order_no"));

        TenantPlanFulfillmentResult dupResult = service.fulfillPaidOrder(new TenantPlanFulfillmentCommand(
                "BO_DUP", 103L, 10L, "RENEW", TenantPlanTier.STANDARD, "YEARLY"));
        assertEquals(TenantPlanFulfillmentResult.Outcome.ALREADY_FULFILLED, dupResult.outcome());

        // 正常续费验证写入顺延时间
        when(fulfillmentMapper.selectByOrderNo("BO_RENEW")).thenReturn(null);
        when(fulfillmentMapper.insert(any(TenantPlanFulfillmentDO.class))).thenReturn(1);
        when(tenantMapper.upgradePlanWithExpireAt(eq(103L), eq(4L), eq(5L), eq("STANDARD"), any(), any()))
                .thenReturn(1);
        TenantPlanFulfillmentResult renew = service.fulfillPaidOrder(new TenantPlanFulfillmentCommand(
                "BO_RENEW", 103L, 10L, "RENEW", TenantPlanTier.STANDARD, "YEARLY"));
        assertEquals(TenantPlanFulfillmentResult.Outcome.FULFILLED, renew.outcome());
        ArgumentCaptor<LocalDateTime> expireCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(tenantMapper).upgradePlanWithExpireAt(
                eq(103L), eq(4L), eq(5L), eq("STANDARD"), any(), expireCaptor.capture());
        assertEquals(future.plusYears(1), expireCaptor.getValue());
    }

    @Test
    void refundBarrierEnforcesMutualExclusionWithFulfillmentInBothDirections() {
        // 1. 首次预约墓碑写入 ABORTED_FOR_REFUND（可空 newExpireAt / appliedPlanVersion）
        TenantDO tenant = activeTeamTenant(200L, "FREE", 0L, null);
        when(tenantMapper.selectTenantForFulfillmentUpdate(200L)).thenReturn(tenant);
        when(fulfillmentMapper.selectByOrderNo("BO_BAR_1")).thenReturn(null);
        when(fulfillmentMapper.insert(any(TenantPlanFulfillmentDO.class))).thenReturn(1);

        TenantPlanRefundBarrierResult reserved = service.reserveRefundBarrier(new TenantPlanRefundBarrierCommand(
                "BO_BAR_1", 200L, 10L, "UPGRADE", "FREE", TenantPlanTier.STANDARD, "MONTHLY",
                "LATE_PAID_AFTER_CLOSED"));
        assertEquals(TenantPlanRefundBarrierResult.BARRIER_RESERVED, reserved);
        ArgumentCaptor<TenantPlanFulfillmentDO> captor = ArgumentCaptor.forClass(TenantPlanFulfillmentDO.class);
        verify(fulfillmentMapper).insert(captor.capture());
        assertEquals("ABORTED_FOR_REFUND", captor.getValue().getStatus());
        assertNull(captor.getValue().getNewExpireAt());
        assertNull(captor.getValue().getAppliedPlanVersion());

        // 2. 既有 ABORTED_FOR_REFUND 幂等返 BARRIER_RESERVED，且阻断迟到的 fulfillPaidOrder
        TenantPlanFulfillmentDO tombstone = captor.getValue();
        when(fulfillmentMapper.selectByOrderNo("BO_BAR_1")).thenReturn(tombstone);
        assertEquals(TenantPlanRefundBarrierResult.BARRIER_RESERVED,
                service.reserveRefundBarrier(new TenantPlanRefundBarrierCommand(
                        "BO_BAR_1", 200L, 10L, "UPGRADE", "FREE", TenantPlanTier.STANDARD, "MONTHLY",
                        "LATE_PAID_AFTER_CLOSED")));

        TenantPlanFulfillmentResult blockedFulfill = service.fulfillPaidOrder(new TenantPlanFulfillmentCommand(
                "BO_BAR_1", 200L, 10L, "UPGRADE", TenantPlanTier.STANDARD, "MONTHLY"));
        assertEquals(TenantPlanFulfillmentResult.Outcome.PERMANENT_CONFLICT, blockedFulfill.outcome());
        assertEquals("ORDER_ABORTED_FOR_REFUND", blockedFulfill.conflictReason());
        verify(tenantMapper, never()).upgradePlanWithExpireAt(anyLong(), anyLong(), anyLong(), any(), any(), any());

        // 3. 并发 DuplicateKeyException 撞上墓碑行同样返 PERMANENT_CONFLICT
        when(fulfillmentMapper.selectByOrderNo("BO_BAR_RACE")).thenReturn(null, tombstone);
        when(fulfillmentMapper.insert(any(TenantPlanFulfillmentDO.class)))
                .thenThrow(new DuplicateKeyException("uk_order_no"));
        TenantPlanFulfillmentResult raceBlocked = service.fulfillPaidOrder(new TenantPlanFulfillmentCommand(
                "BO_BAR_RACE", 200L, 10L, "UPGRADE", TenantPlanTier.STANDARD, "MONTHLY"));
        assertEquals(TenantPlanFulfillmentResult.Outcome.PERMANENT_CONFLICT, raceBlocked.outcome());
        assertEquals("ORDER_ABORTED_FOR_REFUND", raceBlocked.conflictReason());

        // 4. 若订单此前已 FULFILLED，reserveRefundBarrier 硬阻断返回 ALREADY_FULFILLED
        TenantPlanFulfillmentDO fulfilled = new TenantPlanFulfillmentDO();
        fulfilled.setOrderNo("BO_ALREADY_OK");
        fulfilled.setStatus("FULFILLED");
        when(fulfillmentMapper.selectByOrderNo("BO_ALREADY_OK")).thenReturn(fulfilled);
        assertEquals(TenantPlanRefundBarrierResult.ALREADY_FULFILLED,
                service.reserveRefundBarrier(new TenantPlanRefundBarrierCommand(
                        "BO_ALREADY_OK", 200L, 10L, "UPGRADE", "FREE", TenantPlanTier.STANDARD, "MONTHLY",
                        "FULFILLMENT_CONFLICT")));
    }

    private TenantDO activeTeamTenant(Long tenantId, String planTier, Long version, LocalDateTime expireAt) {
        TenantDO tenant = new TenantDO();
        tenant.setTenantId(tenantId);
        tenant.setName("Team " + tenantId);
        tenant.setType("TEAM");
        tenant.setPlanTier(planTier);
        tenant.setPlanVersion(version);
        tenant.setPlanExpireAt(expireAt);
        tenant.setStatus(1);
        tenant.setDelFlag(0);
        return tenant;
    }
}
