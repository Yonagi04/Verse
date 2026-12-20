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
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
