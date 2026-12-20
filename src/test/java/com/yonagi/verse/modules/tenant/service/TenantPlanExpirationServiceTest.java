package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantNotificationPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanDowngradeGuardPort;
import com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator;
import com.yonagi.verse.modules.tenant.api.TenantSubscriptionLifecyclePort;
import com.yonagi.verse.modules.tenant.infra.config.TenantPlanProperties;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TenantPlanExpirationServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-03-01T02:00:00Z"), ZoneId.of("Asia/Shanghai")); // 10:00 CST

    private TenantMapper tenantMapper;
    private TenantActivityPort activityPort;
    private TenantNotificationPort notificationPort;
    private TenantRateLimitInvalidator rateLimitInvalidator;
    private StringRedisTemplate redis;
    private TenantPlanDowngradeGuardPort guard;
    private TenantSubscriptionLifecyclePort lifecycleListener;
    private TenantPlanExpirationService service;

    @BeforeEach
    void setUp() {
        tenantMapper = mock(TenantMapper.class);
        activityPort = mock(TenantActivityPort.class);
        notificationPort = mock(TenantNotificationPort.class);
        rateLimitInvalidator = mock(TenantRateLimitInvalidator.class);
        redis = mock(StringRedisTemplate.class);
        guard = mock(TenantPlanDowngradeGuardPort.class);
        lifecycleListener = mock(TenantSubscriptionLifecyclePort.class);
        TenantPlanProperties props = new TenantPlanProperties();
        props.setExpirationBufferMinutes(15);

        service = new TenantPlanExpirationService(
                tenantMapper, props, activityPort, notificationPort, rateLimitInvalidator, redis,
                new SimpleMeterRegistry(), List.of(guard), List.of(lifecycleListener), FIXED_CLOCK);
    }

    @Test
    void downgradesExpiredPaidTeamTenantRecordsSystemActivityAndNotifiesAdmins() {
        LocalDateTime expiredAt = LocalDateTime.of(2026, 3, 1, 9, 0);
        TenantDO tenant = paidTeam(100L, "STANDARD", 3L, expiredAt, null);
        when(guard.evaluateDowngrade(eq(100L), eq(expiredAt), eq(null), any()))
                .thenReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.allow("NO_SUB"));
        when(tenantMapper.selectTenantForFulfillmentUpdate(100L)).thenReturn(tenant);
        when(tenantMapper.downgradeExpiredTenant(eq(100L), eq(3L), eq(4L), any(), any())).thenReturn(1);
        when(tenantMapper.selectActiveAdminUserIds(100L)).thenReturn(List.of(10L, 20L));

        TenantPlanExpirationService.ExpirationOutcome outcome = service.processExpiredCandidate(tenant);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.DOWNGRADED, outcome);

        verify(tenantMapper).downgradeExpiredTenant(eq(100L), eq(3L), eq(4L), any(), any());
        verify(lifecycleListener).onTenantPlanDowngradedInTx(100L);
        verify(activityPort).recordSystemPlanActivity(eq(100L), anyString(),
                eq(TenantActivityType.TENANT_PLAN_DOWNGRADED), eq("TeamA"), any(Map.class));
        verify(rateLimitInvalidator).invalidateTenantRpm(100L);
        verify(notificationPort).publishNotification(eq(100L), eq("SYSTEM"), eq("WARNING"),
                anyString(), anyString(), eq(null), eq(List.of(10L, 20L)));
    }

    @Test
    void skipsNullExpireAtLegacyTenantAndGracePeriodAndHealsDriftUnderLock() {
        // 1. 历史 plan_expire_at IS NULL 租户绝不降级
        TenantDO legacy = paidTeam(101L, "PREMIUM", 1L, null, null);
        when(guard.evaluateDowngrade(eq(101L), eq(null), eq(null), any()))
                .thenReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.allow("OK"));
        when(tenantMapper.selectTenantForFulfillmentUpdate(101L)).thenReturn(legacy);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED, service.processExpiredCandidate(legacy));
        verify(tenantMapper, never()).downgradeExpiredTenant(eq(101L), anyLong(), any(), any(), any());

        // 2. 守卫返回 DEFER -> 暂缓不拿锁
        LocalDateTime expiredAt = LocalDateTime.of(2026, 3, 1, 9, 0);
        TenantDO inFlight = paidTeam(102L, "STANDARD", 2L, expiredAt, null);
        when(guard.evaluateDowngrade(eq(102L), eq(expiredAt), eq(null), any()))
                .thenReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.defer("IN_FLIGHT"));
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.DEFERRED, service.processExpiredCandidate(inFlight));
        verify(tenantMapper, never()).selectTenantForFulfillmentUpdate(102L);

        // 3. 守卫返回 SYNC_GRACE_UNTIL -> 持锁自愈写 plan_grace_until 而不降级
        LocalDateTime syncedGrace = LocalDateTime.of(2026, 3, 4, 9, 0);
        TenantDO drift = paidTeam(103L, "STANDARD", 2L, expiredAt, null);
        when(guard.evaluateDowngrade(eq(103L), eq(expiredAt), eq(null), any()))
                .thenReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.syncGraceUntil(syncedGrace, "SYNC"));
        when(tenantMapper.selectTenantForFulfillmentUpdate(103L)).thenReturn(drift);
        when(tenantMapper.updatePlanGraceUntil(103L, syncedGrace)).thenReturn(1);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.HEALED, service.processExpiredCandidate(drift));
        verify(tenantMapper).updatePlanGraceUntil(103L, syncedGrace);
        verify(tenantMapper, never()).downgradeExpiredTenant(eq(103L), anyLong(), any(), any(), any());
    }

    @Test
    void reevaluatesGuardsUnderRowLockEliminatingToctouAndChecksHealedRowCount() {
        LocalDateTime expiredAt = LocalDateTime.of(2026, 3, 1, 9, 0);

        // B-11：锁前评估 ALLOW，拿 t_tenant FOR UPDATE 锁后并发新开在途续费单导致守卫转 DEFER -> 禁止误降级
        TenantDO raced = paidTeam(104L, "STANDARD", 5L, expiredAt, null);
        when(guard.evaluateDowngrade(eq(104L), eq(expiredAt), eq(null), any()))
                .thenReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.allow("NO_SUB"))
                .thenReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.defer("IN_FLIGHT_AUTO_RENEW"));
        when(tenantMapper.selectTenantForFulfillmentUpdate(104L)).thenReturn(raced);

        assertEquals(TenantPlanExpirationService.ExpirationOutcome.DEFERRED, service.processExpiredCandidate(raced));
        verify(tenantMapper, never()).downgradeExpiredTenant(eq(104L), anyLong(), any(), any(), any());
        verify(lifecycleListener, never()).onTenantPlanDowngradedInTx(104L);

        // I-15：自愈写入被并发修改返回 0 行时不误记 HEALED
        LocalDateTime syncedGrace = LocalDateTime.of(2026, 3, 4, 9, 0);
        TenantDO staleHeal = paidTeam(105L, "STANDARD", 2L, expiredAt, null);
        when(guard.evaluateDowngrade(eq(105L), eq(expiredAt), eq(null), any()))
                .thenReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.syncGraceUntil(syncedGrace, "SYNC"));
        when(tenantMapper.selectTenantForFulfillmentUpdate(105L)).thenReturn(staleHeal);
        when(tenantMapper.updatePlanGraceUntil(105L, syncedGrace)).thenReturn(0);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED, service.processExpiredCandidate(staleHeal));
    }

    @Test
    @SuppressWarnings("unchecked")
    void coversSpringConstructorsTxTemplateSyncExpireAtEdgeSkipsAfterCommitAndCacheFailures() {
        TenantPlanProperties props = new TenantPlanProperties();
        props.setExpirationBufferMinutes(15);

        // 1. Spring ObjectProvider 构造器（provider 为空 / 非空返回 PlatformTransactionManager）与 null 列表/时钟兜底
        PlatformTransactionManager txMgr = mock(PlatformTransactionManager.class);
        when(txMgr.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ObjectProvider<PlatformTransactionManager> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(txMgr);

        TenantPlanExpirationService txService = new TenantPlanExpirationService(
                tenantMapper, props, activityPort, notificationPort, rateLimitInvalidator, redis,
                new SimpleMeterRegistry(), List.of(guard), List.of(lifecycleListener), provider);
        TenantPlanExpirationService nullProviderSvc = new TenantPlanExpirationService(
                tenantMapper, props, activityPort, notificationPort, rateLimitInvalidator, redis,
                new SimpleMeterRegistry(), null, null, (ObjectProvider<PlatformTransactionManager>) null);
        TenantPlanExpirationService nullClockSvc = new TenantPlanExpirationService(
                tenantMapper, props, activityPort, notificationPort, rateLimitInvalidator, redis,
                new SimpleMeterRegistry(), null, null, null, null);

        // 2. computeEffectiveExpireAt 全分支
        LocalDateTime exp = LocalDateTime.of(2026, 3, 1, 9, 0);
        LocalDateTime laterGrace = LocalDateTime.of(2026, 3, 4, 9, 0);
        LocalDateTime earlierGrace = LocalDateTime.of(2026, 2, 28, 9, 0);
        assertNull(TenantPlanExpirationService.computeEffectiveExpireAt(null, laterGrace));
        assertEquals(laterGrace, TenantPlanExpirationService.computeEffectiveExpireAt(exp, laterGrace));
        assertEquals(exp, TenantPlanExpirationService.computeEffectiveExpireAt(exp, earlierGrace));
        assertEquals(exp, TenantPlanExpirationService.computeEffectiveExpireAt(exp, null));

        // 3. null 候选 / null tenantId / 未知 planTier DEFER 指标兜底
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                txService.processExpiredCandidate(null));
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                txService.processExpiredCandidate(new TenantDO()));

        TenantDO nullTier = paidTeam(200L, null, null, exp, null);
        doReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.defer("WAIT"))
                .when(guard).evaluateDowngrade(eq(200L), any(), any(), any());
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.DEFERRED,
                txService.processExpiredCandidate(nullTier));

        // 4. 事务模板执行：锁行缺失 / 停用 / 已删除 / PERSONAL / FREE 全部返回 SKIPPED
        doReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.allow("OK"))
                .when(guard).evaluateDowngrade(anyLong(), any(), any(), any());
        when(tenantMapper.selectTenantForFulfillmentUpdate(201L)).thenReturn(null);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                txService.processExpiredCandidate(paidTeam(201L, "STANDARD", 1L, exp, null)));

        TenantDO inactive = paidTeam(202L, "STANDARD", 1L, exp, null);
        inactive.setStatus(0);
        when(tenantMapper.selectTenantForFulfillmentUpdate(202L)).thenReturn(inactive);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                txService.processExpiredCandidate(inactive));

        TenantDO deleted = paidTeam(203L, "STANDARD", 1L, exp, null);
        deleted.setDelFlag(1);
        when(tenantMapper.selectTenantForFulfillmentUpdate(203L)).thenReturn(deleted);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                txService.processExpiredCandidate(deleted));

        TenantDO personal = paidTeam(204L, "STANDARD", 1L, exp, null);
        personal.setType("PERSONAL");
        when(tenantMapper.selectTenantForFulfillmentUpdate(204L)).thenReturn(personal);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                txService.processExpiredCandidate(personal));

        TenantDO freeTeam = paidTeam(205L, "FREE", 1L, exp, null);
        when(tenantMapper.selectTenantForFulfillmentUpdate(205L)).thenReturn(freeTeam);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                txService.processExpiredCandidate(freeTeam));

        // 5. SYNC_EXPIRE_AT：成功自愈 / CAS=0 返回 SKIPPED / targetTime 不晚于当前 expireAt 走常规判断
        LocalDateTime healedExp = LocalDateTime.of(2026, 4, 1, 9, 0);
        TenantDO expDrift = paidTeam(206L, "STANDARD", null, exp, null);
        doReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.syncExpireAt(healedExp, "EXT"))
                .when(guard).evaluateDowngrade(eq(206L), any(), any(), any());
        when(tenantMapper.selectTenantForFulfillmentUpdate(206L)).thenReturn(expDrift);
        when(tenantMapper.syncPlanExpireAt(206L, 0L, healedExp)).thenReturn(1, 0);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.HEALED,
                service.processExpiredCandidate(expDrift));
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                service.processExpiredCandidate(expDrift));

        // targetTime <= currentExpireAt 或 targetTime == null 不自愈，落入后续逻辑
        TenantDO notLater = paidTeam(207L, "STANDARD", 1L, exp, laterGrace);
        doReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.syncExpireAt(earlierGrace, "OLD"))
                .when(guard).evaluateDowngrade(eq(207L), any(), any(), any());
        when(tenantMapper.selectTenantForFulfillmentUpdate(207L)).thenReturn(notLater);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                service.processExpiredCandidate(notLater));

        // 6. SYNC_GRACE_UNTIL：已有更晚 planGraceUntil 不重复写 / 已有更早 planGraceUntil 覆盖写
        TenantDO hasLaterGrace = paidTeam(208L, "STANDARD", 1L, exp, LocalDateTime.of(2026, 3, 10, 0, 0));
        doReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.syncGraceUntil(laterGrace, "G"))
                .when(guard).evaluateDowngrade(eq(208L), any(), any(), any());
        when(tenantMapper.selectTenantForFulfillmentUpdate(208L)).thenReturn(hasLaterGrace);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                service.processExpiredCandidate(hasLaterGrace));

        TenantDO hasEarlierGrace = paidTeam(209L, "STANDARD", 1L, exp, earlierGrace);
        doReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.syncGraceUntil(laterGrace, "G2"))
                .when(guard).evaluateDowngrade(eq(209L), any(), any(), any());
        when(tenantMapper.selectTenantForFulfillmentUpdate(209L)).thenReturn(hasEarlierGrace);
        when(tenantMapper.updatePlanGraceUntil(209L, laterGrace)).thenReturn(1);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.HEALED,
                service.processExpiredCandidate(hasEarlierGrace));

        // 7. 降级 CAS=0 返回 SKIPPED；多守卫（返回 null / 空白原因 / 第二个守卫）；无管理员不发通知；afterCommit 缓存异常安全消化
        TenantPlanDowngradeGuardPort nullDecGuard = mock(TenantPlanDowngradeGuardPort.class);
        TenantPlanDowngradeGuardPort blankAllowGuard = mock(TenantPlanDowngradeGuardPort.class);
        TenantPlanDowngradeGuardPort secondAllowGuard = mock(TenantPlanDowngradeGuardPort.class);
        when(nullDecGuard.evaluateDowngrade(anyLong(), any(), any(), any())).thenReturn(null);
        when(blankAllowGuard.evaluateDowngrade(anyLong(), any(), any(), any()))
                .thenReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.allow("  "));
        when(secondAllowGuard.evaluateDowngrade(anyLong(), any(), any(), any()))
                .thenReturn(TenantPlanDowngradeGuardPort.DowngradeDecision.allow("G2"));

        TenantPlanExpirationService multiGuardSvc = new TenantPlanExpirationService(
                tenantMapper, props, activityPort, notificationPort, rateLimitInvalidator, redis,
                new SimpleMeterRegistry(), List.of(nullDecGuard, blankAllowGuard, secondAllowGuard),
                List.of(lifecycleListener), FIXED_CLOCK);

        TenantDO casZero = paidTeam(210L, "PREMIUM", 2L, exp, null);
        when(tenantMapper.selectTenantForFulfillmentUpdate(210L)).thenReturn(casZero);
        when(tenantMapper.downgradeExpiredTenant(eq(210L), eq(2L), eq(3L), any(), any())).thenReturn(0);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.SKIPPED,
                multiGuardSvc.processExpiredCandidate(casZero));

        // 活跃事务下注册 afterCommit 回调 + adminIds 为空 + Redis/RateLimit 失效异常均被消化
        TenantDO okNoAdmins = paidTeam(211L, "PREMIUM", 2L, exp, null);
        when(tenantMapper.selectTenantForFulfillmentUpdate(211L)).thenReturn(okNoAdmins);
        when(tenantMapper.downgradeExpiredTenant(eq(211L), eq(2L), eq(3L), any(), any())).thenReturn(1);
        when(tenantMapper.selectActiveAdminUserIds(211L)).thenReturn(List.of());
        doThrow(new RuntimeException("redis err")).when(redis).delete(anyString());
        doThrow(new RuntimeException("rl err")).when(rateLimitInvalidator).invalidateTenantRpm(211L);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertEquals(TenantPlanExpirationService.ExpirationOutcome.DOWNGRADED,
                    nullProviderSvc.processExpiredCandidate(okNoAdmins));
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            verify(rateLimitInvalidator).invalidateTenantRpm(211L);
            verify(notificationPort, never()).publishNotification(
                    eq(211L), anyString(), anyString(), anyString(), anyString(), any(), anyList());
        } finally {
            TransactionSynchronizationManager.clear();
        }

        // 无管理员为 null 列表分支（nullClockSvc）
        when(tenantMapper.selectActiveAdminUserIds(212L)).thenReturn(null);
        TenantDO nullAdmins = paidTeam(212L, "STANDARD", 1L, LocalDateTime.of(2020, 1, 1, 0, 0), null);
        when(tenantMapper.selectTenantForFulfillmentUpdate(212L)).thenReturn(nullAdmins);
        when(tenantMapper.downgradeExpiredTenant(eq(212L), eq(1L), eq(2L), any(), any())).thenReturn(1);
        assertEquals(TenantPlanExpirationService.ExpirationOutcome.DOWNGRADED,
                nullClockSvc.processExpiredCandidate(nullAdmins));
    }

    private static TenantDO paidTeam(Long id, String tier, Long version,
                                     LocalDateTime expireAt, LocalDateTime graceUntil) {
        TenantDO t = new TenantDO();
        t.setTenantId(id);
        t.setName("TeamA");
        t.setType("TEAM");
        t.setStatus(1);
        t.setDelFlag(0);
        t.setPlanTier(tier);
        t.setPlanVersion(version);
        t.setPlanExpireAt(expireAt);
        t.setPlanGraceUntil(graceUntil);
        return t;
    }
}
