package com.yonagi.verse.modules.billing.infra.adapter;

import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.service.BillingRemoteUnbindExecutor;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionNoticeService;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionTxService;
import com.yonagi.verse.modules.tenant.api.TenantPlanDowngradeGuardPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BillingSubscriptionLifecycleAndGuardTest {

    @Test
    void lifecycleAdapterFreezesSubscriptionsAndNotifiesRemainingAdminsOnSubscriberRevocation() {
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingSubscriptionTxService txService = mock(BillingSubscriptionTxService.class);
        BillingRemoteUnbindExecutor unbindExecutor = mock(BillingRemoteUnbindExecutor.class);
        BillingSubscriptionNoticeService noticeService = mock(BillingSubscriptionNoticeService.class);
        TenantPlanFulfillmentPort fulfillmentPort = mock(TenantPlanFulfillmentPort.class);

        BillingSubscriptionLifecycleAdapter adapter = new BillingSubscriptionLifecycleAdapter(
                subMapper, txService, unbindExecutor, noticeService, fulfillmentPort);

        BillingSubscriptionDO sub = new BillingSubscriptionDO();
        sub.setSubscriptionNo("SUB_1");
        sub.setTenantId(100L);
        sub.setSubscriberUserId(10L);
        sub.setPlanTier("STANDARD");
        sub.setStatus(BillingSubscriptionStatus.PAST_DUE.name());
        when(subMapper.selectLifecycleManagedByTenantAndSubscriberForUpdate(100L, 10L)).thenReturn(List.of(sub));
        when(txService.freezeSubscriptionsInCurrentTx(
                List.of(sub), BillingSubscriptionCancelSource.SUBSCRIBER_LEFT, false, true))
                .thenReturn(List.of(new BillingSubscriptionTxService.FrozenSubscription(sub, true, true)));

        adapter.onSubscriberAccessRevokedInTx(100L, 10L, "SUBSCRIBER_LEFT");

        verify(fulfillmentPort).updatePlanGraceUntil(100L, null);
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_1");
        verify(noticeService).dispatchSubscriptionUnboundNotice(
                sub, BillingSubscriptionCancelSource.SUBSCRIBER_LEFT, 10L);

        // 向上直连升级替换低档订阅
        when(subMapper.selectLifecycleManagedByTenantForUpdate(100L)).thenReturn(List.of(sub));
        when(txService.freezeSubscriptionsInCurrentTx(
                List.of(sub), BillingSubscriptionCancelSource.PLAN_UPGRADED, true, true))
                .thenReturn(List.of(new BillingSubscriptionTxService.FrozenSubscription(sub, false, true)));
        adapter.onPlanDirectlyUpgradedInTx(100L, TenantPlanTier.PREMIUM);
        verify(txService).freezeSubscriptionsInCurrentTx(
                List.of(sub), BillingSubscriptionCancelSource.PLAN_UPGRADED, true, true);

        // B-05：租户降级彻底终止残留订阅并在事务提交后执行远程解约
        BillingSubscriptionDO straySub = new BillingSubscriptionDO();
        straySub.setSubscriptionNo("SUB_STRAY_DG");
        straySub.setTenantId(100L);
        when(txService.terminateAllOnDowngradeInCurrentTx(100L))
                .thenReturn(List.of(new BillingSubscriptionTxService.FrozenSubscription(straySub, false, true)));
        adapter.onTenantPlanDowngradedInTx(100L);
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_STRAY_DG");
    }

    @Test
    void accountClosureParticipantEnforcesLockOrderAndAsyncCleanerProvidesFallback() {
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingSubscriptionTxService txService = mock(BillingSubscriptionTxService.class);
        BillingRemoteUnbindExecutor unbindExecutor = mock(BillingRemoteUnbindExecutor.class);
        BillingSubscriptionNoticeService noticeService = mock(BillingSubscriptionNoticeService.class);
        TenantPlanFulfillmentPort fulfillmentPort = mock(TenantPlanFulfillmentPort.class);

        BillingAccountClosureSyncParticipant participant = new BillingAccountClosureSyncParticipant(
                subMapper, txService, unbindExecutor, noticeService, fulfillmentPort);
        assertEquals(20, participant.order());

        BillingSubscriptionDO sub = new BillingSubscriptionDO();
        sub.setSubscriptionNo("SUB_CLOSE_1");
        sub.setTenantId(100L);
        sub.setSubscriberUserId(10L);
        sub.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        when(subMapper.selectLifecycleManagedBySubscriberForUpdate(10L)).thenReturn(List.of(sub));
        when(txService.freezeSubscriptionsInCurrentTx(
                List.of(sub), BillingSubscriptionCancelSource.SUBSCRIBER_ACCOUNT_CLOSED, false, false))
                .thenReturn(List.of(new BillingSubscriptionTxService.FrozenSubscription(sub, false, true)));

        participant.onAccountClosedInTx(10L, null);
        // Phase 4 严格 recordActivity = false（零 t_tenant 访问）
        verify(txService).freezeSubscriptionsInCurrentTx(
                List.of(sub), BillingSubscriptionCancelSource.SUBSCRIBER_ACCOUNT_CLOSED, false, false);
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_CLOSE_1");
        verify(noticeService).dispatchSubscriptionUnboundNotice(
                sub, BillingSubscriptionCancelSource.SUBSCRIBER_ACCOUNT_CLOSED, 10L);

        // B-10：账号注销异步兜底恢复同步 Phase 4 已冻结但 afterCommit 崩溃遗漏的宽限期、远程解约与站内信
        BillingSubscriptionDO crashedAfterFreeze = new BillingSubscriptionDO();
        crashedAfterFreeze.setSubscriptionNo("SUB_CRASH_1");
        crashedAfterFreeze.setTenantId(100L);
        crashedAfterFreeze.setSubscriberUserId(10L);
        crashedAfterFreeze.setStatus(BillingSubscriptionStatus.CANCELED_AT_PERIOD_END.name());
        crashedAfterFreeze.setGraceUntil(LocalDateTime.of(2026, 3, 4, 10, 0));
        crashedAfterFreeze.setPendingRemoteUnbind(1);
        when(subMapper.selectLifecycleManagedBySubscriber(10L)).thenReturn(List.of());
        when(subMapper.selectAccountClosedBySubscriber(10L)).thenReturn(List.of(crashedAfterFreeze));

        BillingUserClosedAsyncCleaner cleaner = new BillingUserClosedAsyncCleaner(
                subMapper, txService, unbindExecutor, noticeService, fulfillmentPort);
        assertEquals(30, cleaner.order());
        cleaner.cleanClosedUser(10L);

        verify(fulfillmentPort).updatePlanGraceUntil(100L, null);
        verify(unbindExecutor).executeUnbindBySubscriptionNo("SUB_CRASH_1");
        verify(noticeService).dispatchSubscriptionUnboundNotice(
                crashedAfterFreeze, BillingSubscriptionCancelSource.SUBSCRIBER_ACCOUNT_CLOSED, 10L);
    }

    @Test
    void downgradeGuardIsStrictlyReadOnlyWith24hDriftCeiling() {
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingSubscriptionDowngradeGuardAdapter guard =
                new BillingSubscriptionDowngradeGuardAdapter(subMapper, orderMapper);

        LocalDateTime now = LocalDateTime.of(2026, 3, 2, 10, 0);

        // 1. 存在在途自动续费单 -> DEFER
        when(orderMapper.countInFlightAutoRenewByTenant(100L)).thenReturn(1);
        assertEquals(TenantPlanDowngradeGuardPort.Action.DEFER,
                guard.evaluateDowngrade(100L, now.minusHours(1), null, now).action());

        // 2. 无在途单且无活跃订阅 -> ALLOW
        when(orderMapper.countInFlightAutoRenewByTenant(100L)).thenReturn(0);
        when(subMapper.selectActiveByTenant(100L)).thenReturn(null);
        assertEquals(TenantPlanDowngradeGuardPort.Action.ALLOW,
                guard.evaluateDowngrade(100L, now.minusHours(1), null, now).action());
        assertFalse(guard.hasActiveAutoRenewal(100L));

        // 3. PAST_DUE 宽限期未到且 t_tenant.plan_grace_until 缺失 -> SYNC_GRACE_UNTIL
        BillingSubscriptionDO pastDue = new BillingSubscriptionDO();
        pastDue.setStatus(BillingSubscriptionStatus.PAST_DUE.name());
        pastDue.setGraceUntil(now.plusDays(2));
        when(subMapper.selectActiveByTenant(100L)).thenReturn(pastDue);
        TenantPlanDowngradeGuardPort.DowngradeDecision syncGrace =
                guard.evaluateDowngrade(100L, now.minusHours(1), null, now);
        assertEquals(TenantPlanDowngradeGuardPort.Action.SYNC_GRACE_UNTIL, syncGrace.action());
        assertEquals(now.plusDays(2), syncGrace.targetTime());
        assertTrue(guard.hasPastDueAutoRenewal(100L));

        // 4. ACTIVE 订阅在 24h 滞留缓冲内 -> DEFER；超过 24h 上限 -> ALLOW（防永久不降级）
        BillingSubscriptionDO active = new BillingSubscriptionDO();
        active.setSubscriptionNo("SUB_A1");
        active.setProvider("STRIPE");
        active.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        active.setCurrentPeriodEnd(now.minusHours(5));
        when(subMapper.selectActiveByTenant(100L)).thenReturn(active);
        assertTrue(guard.hasActiveAutoRenewal(100L));
        assertFalse(guard.hasPastDueAutoRenewal(100L));
        assertEquals(TenantPlanDowngradeGuardPort.Action.DEFER,
                guard.evaluateDowngrade(100L, now.minusHours(5), null, now).action());

        active.setCurrentPeriodEnd(now.minusHours(25));
        assertEquals(TenantPlanDowngradeGuardPort.Action.ALLOW,
                guard.evaluateDowngrade(100L, now.minusHours(25), null, now).action());
    }
}
