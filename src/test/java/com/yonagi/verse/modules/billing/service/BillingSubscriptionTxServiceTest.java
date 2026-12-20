package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingRemoteUnbindMode;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingPromoUsageDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingPromoUsageMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 覆盖 {@link BillingSubscriptionTxService} 全量状态机转移、并发 CAS 冲突与补偿分支。
 */
class BillingSubscriptionTxServiceTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-20T02:00:00Z"), SHANGHAI);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 20, 10, 0);

    private BillingSubscriptionMapper subMapper;
    private BillingPromoUsageMapper promoMapper;
    private BillingOrderMapper orderMapper;
    private BillingRefundMapper refundMapper;
    private BillingProperties properties;
    private TenantMembershipPort membership;
    private TenantActivityPort activityPort;
    private SimpleMeterRegistry meterRegistry;
    private BillingSubscriptionTxService tx;

    @BeforeEach
    void setUp() {
        subMapper = mock(BillingSubscriptionMapper.class);
        promoMapper = mock(BillingPromoUsageMapper.class);
        orderMapper = mock(BillingOrderMapper.class);
        refundMapper = mock(BillingRefundMapper.class);
        properties = new BillingProperties();
        membership = mock(TenantMembershipPort.class);
        activityPort = mock(TenantActivityPort.class);
        meterRegistry = new SimpleMeterRegistry();
        tx = new BillingSubscriptionTxService(
                subMapper, promoMapper, orderMapper, refundMapper, properties,
                membership, activityPort, meterRegistry, FIXED_CLOCK);
    }

    @Test
    void constructorsAndPendingCheckoutAndSignFailedAndConflictTermination() {
        // 8 参生产构造器与 null 时钟构造器均可正常构建
        BillingSubscriptionTxService prodTx = new BillingSubscriptionTxService(
                subMapper, promoMapper, orderMapper, refundMapper, properties,
                membership, activityPort, meterRegistry);
        BillingSubscriptionTxService nullClockTx = new BillingSubscriptionTxService(
                subMapper, promoMapper, orderMapper, refundMapper, properties,
                membership, activityPort, meterRegistry, null);
        assertNotNull(prodTx);
        assertNotNull(nullClockTx);

        // recordPendingCheckoutTx：空参数保护与正常回写
        tx.recordPendingCheckoutTx(null, 1L, "cus_1", NOW);
        tx.recordPendingCheckoutTx("SUB_1", null, "cus_1", NOW);
        verify(subMapper, never()).casRecordPendingCheckout(any(), any(), any(), any());
        tx.recordPendingCheckoutTx("SUB_1", 1L, "  ", NOW.plusMinutes(5));
        verify(subMapper).casRecordPendingCheckout("SUB_1", 1L, null, NOW.plusMinutes(5));

        // markSignFailedIfPendingTx：空/不存在/非 PENDING_SIGN 忽略；有/无渠道协议与 CAS 失败
        assertTrue(tx.markSignFailedIfPendingTx(" ", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED).isEmpty());
        assertTrue(tx.markSignFailedIfPendingTx("SUB_NONE",
                BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED).isEmpty());
        BillingSubscriptionDO activeSub = sub("SUB_ACT", BillingSubscriptionStatus.ACTIVE, "STRIPE");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_ACT")).thenReturn(activeSub);
        assertTrue(tx.markSignFailedIfPendingTx("SUB_ACT",
                BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED).isEmpty());

        BillingSubscriptionDO pendingWithRemote = sub("SUB_P1", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        pendingWithRemote.setProviderSubscriptionId("AGR_1");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_P1")).thenReturn(pendingWithRemote);
        when(subMapper.casTransitionToStopped(eq("SUB_P1"), eq("PENDING_SIGN"), eq(1L), eq("SIGN_FAILED"),
                eq("AGR_1"), eq("INITIAL_SIGN_FAILED"), eq(NOW), eq(1), eq("IMMEDIATE"), eq(NOW))).thenReturn(1);
        assertEquals(List.of("SUB_P1"),
                tx.markSignFailedIfPendingTx("SUB_P1", BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED));

        BillingSubscriptionDO pendingNoRemote = sub("SUB_P2", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_P2")).thenReturn(pendingNoRemote);
        when(subMapper.casTransitionToStopped(eq("SUB_P2"), eq("PENDING_SIGN"), eq(1L), eq("SIGN_FAILED"),
                isNull(), eq("INITIAL_SIGN_FAILED"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(1);
        assertTrue(tx.markSignFailedIfPendingTx("SUB_P2",
                BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED).isEmpty());

        when(subMapper.casTransitionToStopped(eq("SUB_P2"), eq("PENDING_SIGN"), eq(1L), eq("SIGN_FAILED"),
                isNull(), eq("INITIAL_SIGN_FAILED"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(0);
        assertTrue(tx.markSignFailedIfPendingTx("SUB_P2",
                BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED).isEmpty());

        // terminateCycleOnPermanentConflictTx：空/不存在/非 ACTIVE-PAST_DUE/成功（有或无远端）/CAS 冲突抛 ServerException
        assertTrue(tx.terminateCycleOnPermanentConflictTx(null, null).isEmpty());
        assertTrue(tx.terminateCycleOnPermanentConflictTx("SUB_404", null).isEmpty());
        assertTrue(tx.terminateCycleOnPermanentConflictTx("SUB_P2", null).isEmpty());

        BillingSubscriptionDO pastDue = sub("SUB_C1", BillingSubscriptionStatus.PAST_DUE, "STRIPE");
        pastDue.setProviderSubscriptionId("sub_c1");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_C1")).thenReturn(pastDue);
        when(membership.findTenant(100L, false)).thenReturn(Optional.empty());
        doThrow(new RuntimeException("activity down")).when(activityPort)
                .recordSystemPlanActivity(anyLong(), anyString(), any(), anyString(), any());
        when(subMapper.casTransitionToStopped(eq("SUB_C1"), eq("PAST_DUE"), eq(1L), eq("EXPIRED"),
                eq("sub_c1"), eq("PLAN_EXPIRED_DOWNGRADED"), eq(NOW), eq(1), eq("IMMEDIATE"), eq(NOW))).thenReturn(1);
        assertEquals(List.of("SUB_C1"), tx.terminateCycleOnPermanentConflictTx("SUB_C1", null));

        BillingSubscriptionDO activeNoRemote = sub("SUB_C2", BillingSubscriptionStatus.ACTIVE, "ALIPAY");
        activeNoRemote.setPlanTier("");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_C2")).thenReturn(activeNoRemote);
        when(subMapper.casTransitionToStopped(eq("SUB_C2"), eq("ACTIVE"), eq(1L), eq("EXPIRED"),
                isNull(), eq("TENANT_CLOSED"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(1);
        assertTrue(tx.terminateCycleOnPermanentConflictTx(
                "SUB_C2", BillingSubscriptionCancelSource.TENANT_CLOSED).isEmpty());

        when(subMapper.casTransitionToStopped(eq("SUB_C2"), eq("ACTIVE"), eq(1L), eq("EXPIRED"),
                isNull(), eq("TENANT_CLOSED"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(0);
        assertThrows(ServerException.class, () -> tx.terminateCycleOnPermanentConflictTx(
                "SUB_C2", BillingSubscriptionCancelSource.TENANT_CLOSED));
    }

    @Test
    void bindAlipayAgreementOnSignCoversAllOutcomesAndEdgeBranches() {
        // 1. 不存在 -> IGNORED
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.IGNORED,
                tx.bindAlipayAgreementOnSignTx("SUB_404", "AGR_404", "2088").outcome());

        // 2. ACTIVE / PAST_DUE -> ALREADY_ACTIVE
        BillingSubscriptionDO activeSub = sub("SUB_ACT", BillingSubscriptionStatus.ACTIVE, "ALIPAY");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_ACT")).thenReturn(activeSub);
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.ALREADY_ACTIVE,
                tx.bindAlipayAgreementOnSignTx("SUB_ACT", "AGR_ACT", "2088").outcome());
        activeSub.setStatus(BillingSubscriptionStatus.PAST_DUE.name());
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.ALREADY_ACTIVE,
                tx.bindAlipayAgreementOnSignTx("SUB_ACT", "AGR_ACT", "2088").outcome());

        // 3. 终态订阅迟到回调：有协议 ID -> NEEDS_IMMEDIATE_UNBIND；无协议 ID -> IGNORED
        BillingSubscriptionDO stopped = sub("SUB_STOP", BillingSubscriptionStatus.EXPIRED, "ALIPAY");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_STOP")).thenReturn(stopped);
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.NEEDS_IMMEDIATE_UNBIND,
                tx.bindAlipayAgreementOnSignTx("SUB_STOP", "AGR_LATE", "2088").outcome());
        verify(subMapper).casEnqueueRemoteUnbind("SUB_STOP", 1L, "AGR_LATE", NOW);
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.IGNORED,
                tx.bindAlipayAgreementOnSignTx("SUB_STOP", " ", "2088").outcome());

        // 4. 签约人不再是管理员 -> SIGN_FAILED(SUBSCRIBER_LEFT) + 无协议 ID 时 IGNORED
        BillingSubscriptionDO pend1 = sub("SUB_P1", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        pend1.setInitialOrderNo("BO_1");
        BillingOrderDO initOrder = order("BO_1", BillingOrderSource.AUTO_RENEW_INITIAL, "ALIPAY");
        initOrder.setStatus(BillingOrderStatus.INIT.name());
        initOrder.setExpiresAt(NOW.plusMinutes(10));
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_P1")).thenReturn(pend1);
        when(orderMapper.selectByOrderNo("BO_1")).thenReturn(initOrder);
        when(membership.recipientRole(100L, 10L)).thenReturn("MEMBER");
        when(membership.findTenant(100L, true)).thenReturn(Optional.of(tenantSnap(100L)));
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.IGNORED,
                tx.bindAlipayAgreementOnSignTx("SUB_P1", "", "2088").outcome());

        // 5. 租户已停用 -> SIGN_FAILED(TENANT_CLOSED) + NEEDS_IMMEDIATE_UNBIND
        when(membership.recipientRole(100L, 10L)).thenReturn("SUPER_ADMIN");
        when(membership.findTenant(100L, true)).thenReturn(Optional.empty());
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.NEEDS_IMMEDIATE_UNBIND,
                tx.bindAlipayAgreementOnSignTx("SUB_P1", "AGR_TC", "2088").outcome());
        verify(subMapper).casTransitionToStopped(eq("SUB_P1"), eq("PENDING_SIGN"), eq(1L), eq("SIGN_FAILED"),
                eq("AGR_TC"), eq("TENANT_CLOSED"), eq(NOW), eq(1), eq("IMMEDIATE"), eq(NOW));

        // 6. 正常首次绑定成功（refreshed=null 回退 sub）与 CAS 并发失败 -> ALREADY_BOUND_IN_FLIGHT
        when(membership.findTenant(100L, true)).thenReturn(Optional.of(tenantSnap(100L)));
        initOrder.setExpiresAt(null);
        when(subMapper.casBindProviderAgreementFirstTime("SUB_P1", 1L, "AGR_OK", "2088")).thenReturn(1);
        when(subMapper.selectBySubscriptionNo("SUB_P1")).thenReturn(null);
        BillingSubscriptionTxService.AlipaySignBindResult okRes =
                tx.bindAlipayAgreementOnSignTx("SUB_P1", "AGR_OK", "2088");
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.READY_FOR_INITIAL_CHARGE,
                okRes.outcome());
        assertEquals(pend1, okRes.subscription());

        when(subMapper.casBindProviderAgreementFirstTime("SUB_P1", 1L, "AGR_RACE", "2088")).thenReturn(0);
        assertEquals(BillingSubscriptionTxService.AlipaySignBindResult.Outcome.ALREADY_BOUND_IN_FLIGHT,
                tx.bindAlipayAgreementOnSignTx("SUB_P1", "AGR_RACE", "2088").outcome());
    }

    @Test
    void onOrderFulfilledCoversInitialActivationCycleAdvanceAndManualReplacementBranches() {
        // null 订单直接返回空
        assertTrue(tx.onOrderFulfilledTx(null, null, null, null, null, null).isEmpty());

        // 1. AUTO_RENEW_INITIAL：按 initialOrderNo 回退查不到订阅；Promo 折让<=0 与 DuplicateKey 幂等
        BillingOrderDO initNoSubNo = order("BO_NOSUB", BillingOrderSource.AUTO_RENEW_INITIAL, "ALIPAY");
        initNoSubNo.setDiscountCode(BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88);
        initNoSubNo.setOriginalAmountMinor(null);
        initNoSubNo.setAmountMinor(29900L);
        assertTrue(tx.onOrderFulfilledTx(initNoSubNo, null, null, null, null, null).isEmpty());

        // 2. AUTO_RENEW_INITIAL：非 PENDING_SIGN（终态逃逸僵尸订阅 -> 排队立即解约；已 ACTIVE -> 不解约）
        BillingOrderDO escapedOrder = order("BO_ESC", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        escapedOrder.setDiscountCode(BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88);
        escapedOrder.setOriginalAmountMinor(4200L);
        escapedOrder.setAmountMinor(3696L);
        doThrow(new DuplicateKeyException("uk_order")).when(promoMapper).insert(any(BillingPromoUsageDO.class));
        BillingSubscriptionDO frozenSub = sub("SUB_FROZEN", BillingSubscriptionStatus.SIGN_FAILED, "STRIPE");
        when(subMapper.selectByInitialOrderNo("BO_ESC")).thenReturn(frozenSub);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_FROZEN")).thenReturn(frozenSub);
        List<String> escapedUnbind = tx.onOrderFulfilledTx(escapedOrder, null, "sub_esc_1", "cus_1", null, null);
        assertEquals(List.of("SUB_FROZEN"), escapedUnbind);
        verify(subMapper).casEnqueueRemoteUnbind("SUB_FROZEN", 1L, "sub_esc_1", NOW);

        BillingSubscriptionDO alreadyAct = sub("SUB_ALREADY", BillingSubscriptionStatus.ACTIVE, "STRIPE");
        escapedOrder.setSubscriptionNo("SUB_ALREADY");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_ALREADY")).thenReturn(alreadyAct);
        assertTrue(tx.onOrderFulfilledTx(escapedOrder, null, "sub_a", "cus_a", null, null).isEmpty());

        // 3. 激活前签约人失格：无远端协议不排队；CAS=0 抛 ServerException
        BillingSubscriptionDO revNoRemote = sub("SUB_REV0", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        BillingOrderDO revOrder = order("BO_REV0", BillingOrderSource.AUTO_RENEW_INITIAL, "ALIPAY");
        revOrder.setSubscriptionNo("SUB_REV0");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_REV0")).thenReturn(revNoRemote);
        when(membership.recipientRole(100L, 10L)).thenReturn(null);
        when(subMapper.casTransitionToStopped(eq("SUB_REV0"), eq("PENDING_SIGN"), eq(1L),
                eq("CANCELED_AT_PERIOD_END"), isNull(), eq("SUBSCRIBER_INELIGIBLE_AT_ACTIVATION"),
                eq(NOW), eq(0), isNull(), isNull())).thenReturn(1);
        assertTrue(tx.onOrderFulfilledTx(revOrder, null, null, null, null, null).isEmpty());
        when(subMapper.casTransitionToStopped(eq("SUB_REV0"), eq("PENDING_SIGN"), eq(1L),
                eq("CANCELED_AT_PERIOD_END"), isNull(), eq("SUBSCRIBER_INELIGIBLE_AT_ACTIVATION"),
                eq(NOW), eq(0), isNull(), isNull())).thenReturn(0);
        assertThrows(ServerException.class, () -> tx.onOrderFulfilledTx(revOrder, null, null, null, null, null));

        // 4. Stripe 缺失 providerSubscriptionId 禁止激活；Alipay 使用 createTime/now 激活成功；CAS=0 抛 ServerException
        when(membership.recipientRole(100L, 10L)).thenReturn("ADMIN");
        BillingSubscriptionDO stripeMissingId = sub("SUB_STR_NOID", BillingSubscriptionStatus.PENDING_SIGN, "STRIPE");
        BillingOrderDO strOrder = order("BO_STR_NOID", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        strOrder.setSubscriptionNo("SUB_STR_NOID");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_STR_NOID")).thenReturn(stripeMissingId);
        assertThrows(ServerException.class, () -> tx.onOrderFulfilledTx(strOrder, null, " ", null, null, null));

        BillingSubscriptionDO aliPending = sub("SUB_ALI_ACT", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        aliPending.setProviderSubscriptionId("AGR_ALI");
        aliPending.setCreateTime(LocalDateTime.of(2026, 12, 19, 23, 55));
        BillingOrderDO aliOrder = order("BO_ALI_ACT", BillingOrderSource.AUTO_RENEW_INITIAL, "ALIPAY");
        aliOrder.setSubscriptionNo("SUB_ALI_ACT");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_ALI_ACT")).thenReturn(aliPending);
        when(subMapper.selectLifecycleManagedByTenantForUpdate(100L)).thenReturn(List.of());
        when(subMapper.selectLifecycleManagedByTenant(100L)).thenReturn(List.of());
        when(subMapper.casActivate(eq("SUB_ALI_ACT"), eq(1L), eq("AGR_ALI"), isNull(), isNull(),
                eq(NOW), any(), any(), any(), any(), any())).thenReturn(1);
        assertTrue(tx.onOrderFulfilledTx(aliOrder, null, null, null, null, null).isEmpty());

        // Stripe 无 periodStart/periodEnd 且 CAS=0 冲突
        when(subMapper.casActivate(eq("SUB_STR_NOID"), eq(1L), eq("sub_s"), eq("cus_s"), isNull(),
                eq(NOW), eq(NOW.plusMonths(1)), eq(NOW.plusMonths(1)), any(), any(), isNull())).thenReturn(0);
        assertThrows(ServerException.class, () -> tx.onOrderFulfilledTx(strOrder, null, "sub_s", "cus_s", null, null));

        // 5. AUTO_RENEW_CYCLE：空/非活跃/旧周期重放拦截；Alipay 逾期 nextBillingAt<=now 补齐与 Stripe 周期推进及 CAS 冲突
        BillingOrderDO cycNoSub = order("BO_CYC_0", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        assertTrue(tx.onOrderFulfilledTx(cycNoSub, null, null, null, null, null).isEmpty());

        BillingSubscriptionDO stoppedCyc = sub("SUB_CYC_STOP", BillingSubscriptionStatus.EXPIRED, "STRIPE");
        cycNoSub.setSubscriptionNo("SUB_CYC_STOP");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_CYC_STOP")).thenReturn(stoppedCyc);
        assertTrue(tx.onOrderFulfilledTx(cycNoSub, null, null, null, null, null).isEmpty());

        BillingSubscriptionDO activeStr = sub("SUB_CYC_STR", BillingSubscriptionStatus.PAST_DUE, "STRIPE");
        activeStr.setCycleSeq(3);
        BillingOrderDO staleCyc = order("BO_CYC_STALE", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        staleCyc.setSubscriptionNo("SUB_CYC_STR");
        staleCyc.setCycleSeq(3);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_CYC_STR")).thenReturn(activeStr);
        assertTrue(tx.onOrderFulfilledTx(staleCyc, null, null, null, null, null).isEmpty());

        BillingOrderDO freshStrCyc = order("BO_CYC_FRESH", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        freshStrCyc.setSubscriptionNo("SUB_CYC_STR");
        freshStrCyc.setCycleSeq(null);
        TenantPlanFulfillmentResult fulfillRes = TenantPlanFulfillmentResult.fulfilled(
                TenantPlanTier.STANDARD, TenantPlanTier.STANDARD, 3L, NOW.plusMonths(1));
        when(subMapper.casAdvanceCycle(eq("SUB_CYC_STR"), eq("PAST_DUE"), eq(1L), eq(4),
                eq(NOW), eq(NOW.plusMonths(1)), eq(NOW.plusMonths(1)), any(), any(), isNull())).thenReturn(1);
        assertTrue(tx.onOrderFulfilledTx(freshStrCyc, fulfillRes, null, null, null, null).isEmpty());

        BillingSubscriptionDO aliLateCyc = sub("SUB_CYC_ALI", BillingSubscriptionStatus.PAST_DUE, "ALIPAY");
        aliLateCyc.setCycleSeq(null);
        aliLateCyc.setBillingAnchorDay(null);
        aliLateCyc.setNextBillingAt(NOW.minusMonths(2));
        BillingOrderDO aliCycOrder = order("BO_CYC_ALI", BillingOrderSource.AUTO_RENEW_CYCLE, "ALIPAY");
        aliCycOrder.setSubscriptionNo("SUB_CYC_ALI");
        aliCycOrder.setCycleSeq(2);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_CYC_ALI")).thenReturn(aliLateCyc);
        when(subMapper.casAdvanceCycle(eq("SUB_CYC_ALI"), eq("PAST_DUE"), eq(1L), eq(2),
                any(), any(), any(), any(), any(), any())).thenReturn(0);
        assertThrows(ServerException.class, () -> tx.onOrderFulfilledTx(aliCycOrder, null, null, null, null, null));

        // 6. MANUAL UPGRADE 替换同租户其他旧订阅（含无远端协议与 CAS 冲突）
        BillingOrderDO manualUpgrade = order("BO_UPG", BillingOrderSource.MANUAL, "STRIPE");
        manualUpgrade.setOrderType(BillingOrderType.UPGRADE.name());
        BillingSubscriptionDO oldNoRemote = sub("SUB_OLD_NR", BillingSubscriptionStatus.ACTIVE, "ALIPAY");
        BillingSubscriptionDO pendIgnored = sub("SUB_PEND_IG", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        when(subMapper.selectLifecycleManagedByTenantForUpdate(100L)).thenReturn(List.of(pendIgnored, oldNoRemote));
        when(subMapper.casTransitionToStopped(eq("SUB_OLD_NR"), eq("ACTIVE"), eq(1L), eq("REPLACED"),
                isNull(), eq("PLAN_UPGRADED"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(1);
        assertTrue(tx.onOrderFulfilledTx(manualUpgrade, fulfillRes, null, null, null, null).isEmpty());

        when(subMapper.casTransitionToStopped(eq("SUB_OLD_NR"), eq("ACTIVE"), eq(1L), eq("REPLACED"),
                isNull(), eq("PLAN_UPGRADED"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(0);
        assertThrows(ServerException.class,
                () -> tx.onOrderFulfilledTx(manualUpgrade, fulfillRes, null, null, null, null));
    }

    @Test
    void recordStripeCyclePaidOrderCoversIdempotencyStoppedSubAndDuplicateKeyRaces() {
        // 1. 缺发票号、已存在不同状态订单、查无订阅
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.IGNORED,
                tx.recordStripeCyclePaidOrderTx("SUB_1", "sub_1", " ", "pi_1", 4200L, "USD", NOW).outcome());

        BillingOrderDO existingFulfilled = order("BO_F", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        existingFulfilled.setStatus(BillingOrderStatus.FULFILLED.name());
        when(orderMapper.selectByProviderAndInvoiceId("STRIPE", "in_f")).thenReturn(existingFulfilled);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.ALREADY_FULFILLED,
                tx.recordStripeCyclePaidOrderTx("SUB_1", "sub_1", "in_f", "pi_1", 4200L, "USD", NOW).outcome());

        BillingOrderDO existingPaid = order("BO_P", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        existingPaid.setStatus(BillingOrderStatus.PAID.name());
        when(orderMapper.selectByProviderAndInvoiceId("STRIPE", "in_p")).thenReturn(existingPaid);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.READY_FOR_FULFILLMENT,
                tx.recordStripeCyclePaidOrderTx("SUB_1", "sub_1", "in_p", "pi_1", 4200L, "USD", NOW).outcome());

        BillingOrderDO existingOther = order("BO_O", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        existingOther.setStatus(BillingOrderStatus.REFUND_REQUIRED.name());
        when(orderMapper.selectByProviderAndInvoiceId("STRIPE", "in_o")).thenReturn(existingOther);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.IGNORED,
                tx.recordStripeCyclePaidOrderTx("SUB_1", "sub_1", "in_o", "pi_1", 4200L, "USD", NOW).outcome());

        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.IGNORED,
                tx.recordStripeCyclePaidOrderTx("SUB_404", null, "in_404", "pi_1", 4200L, "USD", NOW).outcome());

        // 2. 已停用订阅收到迟到扣款：关闭自动退款 + 重复插入订单/退款幂等收敛
        properties.getAutoRefund().setEnabled(false);
        BillingSubscriptionDO stopped = sub("SUB_ST", BillingSubscriptionStatus.EXPIRED, "STRIPE");
        stopped.setProviderSubscriptionId("sub_st_1");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_ST")).thenReturn(stopped);
        when(membership.findTenant(100L, false)).thenReturn(Optional.of(tenantSnap(100L)));
        BillingOrderDO existingLate = order("BO_LATE", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        existingLate.setProvider("STRIPE");
        when(orderMapper.insert(any(BillingOrderDO.class))).thenThrow(new DuplicateKeyException("dup"));
        when(orderMapper.selectByProviderAndInvoiceId("STRIPE", "in_late_dup")).thenReturn(null, existingLate);
        BillingRefundDO existingRef = new BillingRefundDO();
        existingRef.setId(501L);
        when(refundMapper.selectByProviderAndTradeNo("STRIPE", "pi_late")).thenReturn(existingRef);
        BillingSubscriptionTxService.StripeCycleOrderResult lateRes = tx.recordStripeCyclePaidOrderTx(
                "SUB_ST", null, "in_late_dup", "pi_late", 4200L, "USD", null);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.STOPPED_NEEDS_UNBIND,
                lateRes.outcome());
        assertEquals(501L, lateRes.refundId());

        // 已停用且无渠道订阅 ID、无流水号
        BillingSubscriptionDO stoppedBare = sub("SUB_ST2", BillingSubscriptionStatus.EXPIRED, "STRIPE");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_ST2")).thenReturn(stoppedBare);
        BillingSubscriptionTxService.StripeCycleOrderResult bareRes = tx.recordStripeCyclePaidOrderTx(
                "SUB_ST2", null, "in_bare", null, 0L, "USD", null);
        assertNull(bareRes.unbindSubscriptionNo());
        assertNull(bareRes.refundId());

        // 3. 活跃订阅正常落单与 DuplicateKey 并发分支（concurrentByInvoice / sameClient / 重试耗尽）
        BillingSubscriptionDO active = sub("SUB_ACT", BillingSubscriptionStatus.ACTIVE, "STRIPE");
        active.setCycleSeq(null);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_ACT")).thenReturn(active);
        BillingOrderMapper freshOrderMapper = mock(BillingOrderMapper.class);
        BillingSubscriptionTxService raceTx = new BillingSubscriptionTxService(
                subMapper, promoMapper, freshOrderMapper, refundMapper, properties,
                membership, activityPort, meterRegistry, FIXED_CLOCK);
        BillingSubscriptionTxService.StripeCycleOrderResult ok = raceTx.recordStripeCyclePaidOrderTx(
                "SUB_ACT", "sub_act", "in_ok", "pi_ok", 4200L, "USD", NOW);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.READY_FOR_FULFILLMENT, ok.outcome());
        assertEquals(2, ok.order().getCycleSeq());

        // 并发命中 concurrentByInvoice（FULFILLED / PAID / OTHER）
        when(freshOrderMapper.insert(any(BillingOrderDO.class))).thenThrow(new DuplicateKeyException("dup"));
        when(freshOrderMapper.selectByProviderAndInvoiceId("STRIPE", "in_r1"))
                .thenReturn(null, existingFulfilled);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.ALREADY_FULFILLED,
                raceTx.recordStripeCyclePaidOrderTx("SUB_ACT", "sub_act", "in_r1", "pi_r1", 4200L, "USD", NOW)
                        .outcome());

        when(freshOrderMapper.selectByProviderAndInvoiceId("STRIPE", "in_r2"))
                .thenReturn(null, existingPaid);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.READY_FOR_FULFILLMENT,
                raceTx.recordStripeCyclePaidOrderTx("SUB_ACT", "sub_act", "in_r2", "pi_r2", 4200L, "USD", NOW)
                        .outcome());

        when(freshOrderMapper.selectByProviderAndInvoiceId("STRIPE", "in_r3"))
                .thenReturn(null, existingOther);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.IGNORED,
                raceTx.recordStripeCyclePaidOrderTx("SUB_ACT", "sub_act", "in_r3", "pi_r3", 4200L, "USD", NOW)
                        .outcome());

        // 并发命中 sameClient（PAID / FULFILLED / OTHER）
        BillingOrderDO sameClient = order("BO_SC", BillingOrderSource.AUTO_RENEW_CYCLE, "STRIPE");
        sameClient.setProviderInvoiceId("in_sc1");
        sameClient.setStatus(BillingOrderStatus.PAID.name());
        when(freshOrderMapper.selectByTenantAndClientRequestId(100L, "cyc-st-in_sc1")).thenReturn(sameClient);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.READY_FOR_FULFILLMENT,
                raceTx.recordStripeCyclePaidOrderTx("SUB_ACT", "sub_act", "in_sc1", "pi_sc1", 4200L, "USD", NOW)
                        .outcome());

        sameClient.setProviderInvoiceId("in_sc2");
        sameClient.setStatus(BillingOrderStatus.FULFILLED.name());
        when(freshOrderMapper.selectByTenantAndClientRequestId(100L, "cyc-st-in_sc2")).thenReturn(sameClient);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.ALREADY_FULFILLED,
                raceTx.recordStripeCyclePaidOrderTx("SUB_ACT", "sub_act", "in_sc2", "pi_sc2", 4200L, "USD", NOW)
                        .outcome());

        sameClient.setProviderInvoiceId("in_sc3");
        sameClient.setStatus(BillingOrderStatus.CANCELED.name());
        when(freshOrderMapper.selectByTenantAndClientRequestId(100L, "cyc-st-in_sc3")).thenReturn(sameClient);
        assertEquals(BillingSubscriptionTxService.StripeCycleOrderResult.Outcome.IGNORED,
                raceTx.recordStripeCyclePaidOrderTx("SUB_ACT", "sub_act", "in_sc3", "pi_sc3", 4200L, "USD", NOW)
                        .outcome());

        // 3 次重试均冲突 -> ServerException
        assertThrows(ServerException.class, () -> raceTx.recordStripeCyclePaidOrderTx(
                "SUB_ACT", "sub_act", "in_exhaust", "pi_e", 4200L, "USD", NOW));

        // 1 参 stoppedNeedsUnbind 便捷工厂
        assertEquals("SUB_X", BillingSubscriptionTxService.StripeCycleOrderResult.stoppedNeedsUnbind("SUB_X")
                .unbindSubscriptionNo());
    }

    @Test
    void alipayCycleInitAndFailureAndStripeClaimAndCancelAndProviderSyncAndFreeze() {
        // 1. createAlipayCycleInitOrderTx：已存在 / 正常创建 / 碰撞在途周期单 / 3 次冲突抛异常
        BillingSubscriptionDO aliSub = sub("SUB_ALI", BillingSubscriptionStatus.ACTIVE, "ALIPAY");
        BillingOrderDO existingInit = order("BO_EX", BillingOrderSource.AUTO_RENEW_CYCLE, "ALIPAY");
        when(orderMapper.selectByTenantAndClientRequestId(100L, "cyc-SUB_ALI-c2-a1")).thenReturn(existingInit);
        assertEquals(BillingSubscriptionTxService.AlipayCycleInitResult.Outcome.EXISTING,
                tx.createAlipayCycleInitOrderTx(aliSub, 2, 1).outcome());

        when(orderMapper.selectByTenantAndClientRequestId(100L, "cyc-SUB_ALI-c2-a2")).thenReturn(null);
        assertEquals(BillingSubscriptionTxService.AlipayCycleInitResult.Outcome.CREATED,
                tx.createAlipayCycleInitOrderTx(aliSub, 2, 2).outcome());

        when(orderMapper.insert(any(BillingOrderDO.class))).thenThrow(new DuplicateKeyException("dup"));
        when(orderMapper.selectByTenantAndClientRequestId(100L, "cyc-SUB_ALI-c2-a3"))
                .thenReturn(null, existingInit);
        assertEquals(BillingSubscriptionTxService.AlipayCycleInitResult.Outcome.EXISTING,
                tx.createAlipayCycleInitOrderTx(aliSub, 2, 3).outcome());

        BillingOrderDO activeCycle = order("BO_CYC_ACT", BillingOrderSource.AUTO_RENEW_CYCLE, "ALIPAY");
        when(orderMapper.selectActiveByTenant(100L)).thenReturn(activeCycle);
        assertEquals(BillingSubscriptionTxService.AlipayCycleInitResult.Outcome.IN_FLIGHT_CYCLE_EXISTS,
                tx.createAlipayCycleInitOrderTx(aliSub, 2, 4).outcome());

        when(orderMapper.selectActiveByTenant(100L)).thenReturn(null);
        assertThrows(ServerException.class, () -> tx.createAlipayCycleInitOrderTx(aliSub, 2, 5));

        // 2. recordPaymentFailureTx：查无订阅 / ACTIVE CAS=0 / Stripe 不同发票 / Alipay 多次重试至耗尽
        assertFalse(tx.recordPaymentFailureTx(PaymentProviderType.STRIPE, "NO", null, "in_1", "c", "r", true)
                .shouldAlert());
        BillingSubscriptionDO aliPd = sub("SUB_PD", BillingSubscriptionStatus.PAST_DUE, "ALIPAY");
        aliPd.setRenewalAttemptCount(5);
        aliPd.setGraceUntil(NOW.plusHours(24));
        aliPd.setProviderLatestInvoiceId("in_old");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_PD")).thenReturn(aliPd);
        assertFalse(tx.recordPaymentFailureTx(PaymentProviderType.STRIPE, "SUB_PD", null, "in_other", "c", "r", true)
                .shouldAlert());

        when(subMapper.casClaimPastDueRetry(eq("SUB_PD"), eq(1L), eq(6), eq(NOW))).thenReturn(1);
        BillingSubscriptionTxService.FailureTransitionResult exhaustedFail = tx.recordPaymentFailureTx(
                PaymentProviderType.ALIPAY, "SUB_PD", null, null, "INSUFFICIENT", "余额不足", false);
        assertTrue(exhaustedFail.shouldAlert());
        assertTrue(exhaustedFail.graceExhausted());
        assertEquals(6, exhaustedFail.attemptNo());

        // 3. claimStripePastDueRetryTx / rollbackStripeRetryOnTransientErrorTx / markGraceExhaustedExpiredTx
        assertEquals(BillingSubscriptionTxService.StripeRetryClaimResult.Outcome.SKIP,
                tx.claimStripePastDueRetryTx(null).outcome());
        assertEquals(BillingSubscriptionTxService.StripeRetryClaimResult.Outcome.SKIP,
                tx.claimStripePastDueRetryTx(aliSub).outcome());

        BillingSubscriptionDO strPd = sub("SUB_SPD", BillingSubscriptionStatus.PAST_DUE, "STRIPE");
        strPd.setRenewalAttemptCount(6);
        strPd.setGraceUntil(NOW.plusHours(10));
        assertEquals(BillingSubscriptionTxService.StripeRetryClaimResult.Outcome.EXHAUSTED_NEED_VERIFY,
                tx.claimStripePastDueRetryTx(strPd).outcome());

        strPd.setRenewalAttemptCount(1);
        when(subMapper.casClaimPastDueRetry(eq("SUB_SPD"), eq(1L), eq(2), eq(NOW.plusHours(12)))).thenReturn(1);
        BillingSubscriptionTxService.StripeRetryClaimResult claimed = tx.claimStripePastDueRetryTx(strPd);
        assertEquals(BillingSubscriptionTxService.StripeRetryClaimResult.Outcome.CLAIMED, claimed.outcome());
        assertFalse(claimed.lastAttempt());

        strPd.setRenewalAttemptCount(5);
        when(subMapper.casClaimPastDueRetry(eq("SUB_SPD"), eq(1L), eq(6), eq(NOW.plusMinutes(1)))).thenReturn(1);
        assertTrue(tx.claimStripePastDueRetryTx(strPd).lastAttempt());

        when(subMapper.casClaimPastDueRetry(eq("SUB_SPD"), eq(1L), eq(6), eq(NOW.plusMinutes(1)))).thenReturn(0);
        assertEquals(BillingSubscriptionTxService.StripeRetryClaimResult.Outcome.SKIP,
                tx.claimStripePastDueRetryTx(strPd).outcome());

        tx.rollbackStripeRetryOnTransientErrorTx("SUB_NONE", 1);
        when(subMapper.selectBySubscriptionNo("SUB_SPD")).thenReturn(strPd);
        tx.rollbackStripeRetryOnTransientErrorTx("SUB_SPD", 2);
        verify(subMapper).casRescheduleRetry("SUB_SPD", "PAST_DUE", 1L, 2, NOW.plusMinutes(5));

        assertFalse(tx.markGraceExhaustedExpiredTx(
                "SUB_NONE", BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED));
        strPd.setProviderSubscriptionId("sub_spd_1");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_SPD")).thenReturn(strPd);
        when(subMapper.casTransitionToStopped(eq("SUB_SPD"), eq("PAST_DUE"), eq(1L), eq("EXPIRED"),
                eq("sub_spd_1"), eq("PAYMENT_RETRY_EXHAUSTED"),
                eq(NOW), eq(1), eq("IMMEDIATE"), eq(NOW))).thenReturn(1);
        assertTrue(tx.markGraceExhaustedExpiredTx("SUB_SPD", BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED));
        when(subMapper.casTransitionToStopped(eq("SUB_SPD"), eq("PAST_DUE"), eq(1L), eq("EXPIRED"),
                eq("sub_spd_1"), eq("PAYMENT_RETRY_EXHAUSTED"),
                eq(NOW), eq(1), eq("IMMEDIATE"), eq(NOW))).thenReturn(0);
        assertFalse(tx.markGraceExhaustedExpiredTx("SUB_SPD", BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED));

        // 4. cancelByPlatformAdminTx 全分支
        assertEquals(BillingErrorCodeEnum.BILLING_SUBSCRIPTION_NOT_FOUND.code(),
                assertThrows(ClientException.class, () -> tx.cancelByPlatformAdminTx(100L, "NO")).getErrorCode());

        BillingSubscriptionDO pendCancel = sub("SUB_PC", BillingSubscriptionStatus.PENDING_SIGN, "STRIPE");
        when(subMapper.selectBySubscriptionNoAndTenantForUpdate("SUB_PC", 100L)).thenReturn(pendCancel);
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_STATE_INVALID.code(),
                assertThrows(ClientException.class, () -> tx.cancelByPlatformAdminTx(100L, "SUB_PC")).getErrorCode());

        BillingSubscriptionDO alreadyTerm = sub("SUB_TERM", BillingSubscriptionStatus.CANCELED_AT_PERIOD_END, "STRIPE");
        when(subMapper.selectBySubscriptionNoAndTenantForUpdate("SUB_TERM", 100L)).thenReturn(alreadyTerm);
        assertFalse(tx.cancelByPlatformAdminTx(100L, "SUB_TERM").transitioned());

        BillingSubscriptionDO strActCancel = sub("SUB_SC", BillingSubscriptionStatus.ACTIVE, "STRIPE");
        strActCancel.setProviderSubscriptionId("sub_sc");
        when(subMapper.selectBySubscriptionNoAndTenantForUpdate("SUB_SC", 100L)).thenReturn(strActCancel);
        when(subMapper.casTransitionToStopped(eq("SUB_SC"), eq("ACTIVE"), eq(1L), eq("CANCELED_AT_PERIOD_END"),
                eq("sub_sc"), eq("PLATFORM_ADMIN"), eq(NOW), eq(1), eq("AT_PERIOD_END"), eq(NOW))).thenReturn(1);
        BillingSubscriptionTxService.CancelResult cancelOk = tx.cancelByPlatformAdminTx(100L, "SUB_SC");
        assertTrue(cancelOk.transitioned());
        assertTrue(cancelOk.needsRemoteUnbind());
        assertFalse(cancelOk.shouldClearTenantGrace());

        when(subMapper.casTransitionToStopped(eq("SUB_SC"), eq("ACTIVE"), eq(1L), eq("CANCELED_AT_PERIOD_END"),
                eq("sub_sc"), eq("PLATFORM_ADMIN"), eq(NOW), eq(1), eq("AT_PERIOD_END"), eq(NOW))).thenReturn(0);
        assertThrows(ServerException.class, () -> tx.cancelByPlatformAdminTx(100L, "SUB_SC"));

        // 5. handleProviderSubscriptionSyncTx（5 参 & 6 参）
        assertEquals(BillingSubscriptionTxService.ProviderSyncResult.Outcome.NOOP,
                tx.handleProviderSubscriptionSyncTx(PaymentProviderType.STRIPE, "NO", null, true, true).outcome());

        BillingSubscriptionDO canceledLocal = sub(
                "SUB_CAN", BillingSubscriptionStatus.CANCELED_AT_PERIOD_END, "STRIPE");
        canceledLocal.setProviderSubscriptionId("sub_can");
        canceledLocal.setPendingRemoteUnbind(1);
        canceledLocal.setRemoteUnbindMode(BillingRemoteUnbindMode.AT_PERIOD_END.name());
        canceledLocal.setCancelSource(BillingSubscriptionCancelSource.PROVIDER_USER.name());
        canceledLocal.setGraceUntil(NOW.plusHours(12));
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_CAN")).thenReturn(canceledLocal);
        assertEquals(BillingSubscriptionTxService.ProviderSyncResult.Outcome.FORCE_IMMEDIATE_UNBIND,
                tx.handleProviderSubscriptionSyncTx(PaymentProviderType.STRIPE, "SUB_CAN", "sub_can",
                        false, false, true).outcome());
        assertEquals(BillingSubscriptionTxService.ProviderSyncResult.Outcome.NOOP,
                tx.handleProviderSubscriptionSyncTx(PaymentProviderType.STRIPE, "SUB_CAN", "sub_can",
                        false, false, false).outcome());
        BillingSubscriptionTxService.ProviderSyncResult replayUnbind = tx.handleProviderSubscriptionSyncTx(
                PaymentProviderType.STRIPE, "SUB_CAN", "sub_can", false, true, false);
        assertEquals(BillingSubscriptionTxService.ProviderSyncResult.Outcome.UNBOUND_BY_PROVIDER,
                replayUnbind.outcome());
        assertTrue(replayUnbind.shouldClearTenantGrace());
        verify(subMapper).casMarkRemoteUnbound("SUB_CAN", 1L, NOW);

        BillingSubscriptionDO activeProv = sub("SUB_AP", BillingSubscriptionStatus.PAST_DUE, "ALIPAY");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_AP")).thenReturn(activeProv);
        when(subMapper.casTransitionToStopped(eq("SUB_AP"), eq("PAST_DUE"), eq(1L), eq("CANCELED_AT_PERIOD_END"),
                eq("AGR_AP"), eq("PROVIDER_USER"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(1);
        BillingSubscriptionTxService.ProviderSyncResult provRes = tx.handleProviderSubscriptionSyncTx(
                PaymentProviderType.ALIPAY, "SUB_AP", "AGR_AP", true, null, null);
        assertEquals(BillingSubscriptionTxService.ProviderSyncResult.Outcome.UNBOUND_BY_PROVIDER, provRes.outcome());
        assertTrue(provRes.shouldClearTenantGrace());

        BillingSubscriptionDO pendProv = sub("SUB_PP", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_PP")).thenReturn(pendProv);
        assertEquals(BillingSubscriptionTxService.ProviderSyncResult.Outcome.NOOP,
                tx.handleProviderSubscriptionSyncTx(PaymentProviderType.ALIPAY, "SUB_PP", "AGR_PP",
                        true, null, null).outcome());
        verify(subMapper).casTransitionToStopped(eq("SUB_PP"), eq("PENDING_SIGN"), eq(1L), eq("SIGN_FAILED"),
                eq("AGR_PP"), eq("PROVIDER_USER"), eq(NOW), eq(0), isNull(), isNull());

        // 6. freezeSubscriptionsInNewTx / InCurrentTx / 辅助调度与降级收口
        assertTrue(tx.freezeSubscriptionsInNewTx(null, BillingSubscriptionCancelSource.SUBSCRIBER_LEFT, false, false)
                .isEmpty());
        BillingSubscriptionDO f1 = sub("SUB_F1", BillingSubscriptionStatus.PENDING_SIGN, "STRIPE");
        BillingSubscriptionDO f2 = sub("SUB_F2", BillingSubscriptionStatus.PAST_DUE, "STRIPE");
        f2.setProviderSubscriptionId("sub_f2");
        BillingSubscriptionDO f3 = sub("SUB_F3", BillingSubscriptionStatus.EXPIRED, "STRIPE");
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_F1")).thenReturn(f1);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_F2")).thenReturn(f2);
        when(subMapper.selectBySubscriptionNoForUpdate("SUB_F3")).thenReturn(f3);
        when(subMapper.casTransitionToStopped(eq("SUB_F1"), eq("PENDING_SIGN"), eq(1L), eq("SIGN_FAILED"),
                isNull(), eq("SUBSCRIBER_LEFT"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(1);
        when(subMapper.casTransitionToStopped(eq("SUB_F2"), eq("PAST_DUE"), eq(1L), eq("REPLACED"),
                eq("sub_f2"), eq("SUBSCRIBER_LEFT"), eq(NOW), eq(1), eq("IMMEDIATE"), eq(NOW))).thenReturn(1);
        List<BillingSubscriptionTxService.FrozenSubscription> frozen = tx.freezeSubscriptionsInNewTx(
                Arrays.asList(null, f1, f2, f3), BillingSubscriptionCancelSource.SUBSCRIBER_LEFT, true, true);
        assertEquals(2, frozen.size());
        assertTrue(frozen.get(1).wasPastDue());
        assertTrue(frozen.get(1).needsRemoteUnbind());

        when(subMapper.casTransitionToStopped(eq("SUB_F1"), eq("PENDING_SIGN"), eq(1L), eq("SIGN_FAILED"),
                isNull(), eq("SUBSCRIBER_LEFT"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(0);
        assertThrows(ServerException.class, () -> tx.freezeSubscriptionsInCurrentTx(
                List.of(f1), BillingSubscriptionCancelSource.SUBSCRIBER_LEFT, false, false));

        // 调度辅助方法
        assertFalse(tx.advanceNoticeScheduleTx(null, "T3", NOW));
        when(subMapper.casAdvanceNoticeSchedule("SUB_ALI", 1L, "T3", NOW.plusDays(1))).thenReturn(1);
        assertTrue(tx.advanceNoticeScheduleTx(aliSub, "T3", NOW.plusDays(1)));
        tx.markRemoteUnboundTx("SUB_ALI", 1L);
        verify(subMapper).casMarkRemoteUnbound("SUB_ALI", 1L, NOW);
        assertEquals(1, tx.scheduleRemoteUnbindRetryTx("SUB_ALI", 1L, 0));
        assertEquals(10, tx.scheduleRemoteUnbindRetryTx("SUB_ALI", 1L, 9));
        tx.reschedulePendingSignTx(null, NOW);
        tx.reschedulePendingSignTx(f1, NOW.plusMinutes(5));
        verify(subMapper).casRescheduleRetry("SUB_F1", "PENDING_SIGN", 1L, 0, NOW.plusMinutes(5));
        tx.rescheduleSubscriptionRetryTx(null, NOW);
        tx.rescheduleSubscriptionRetryTx("SUB_ALI", null);
        when(subMapper.selectBySubscriptionNo("SUB_ALI")).thenReturn(aliSub);
        tx.rescheduleSubscriptionRetryTx("SUB_ALI", NOW.plusMinutes(10));
        verify(subMapper).casRescheduleRetry("SUB_ALI", "ACTIVE", 1L, 0, NOW.plusMinutes(10));

        tx.fillLatestInvoiceIdIfAbsentTx(null, "in_1");
        tx.fillLatestInvoiceIdIfAbsentTx("SUB_PD", " ");
        BillingSubscriptionDO pdNoInv = sub("SUB_PD_NOINV", BillingSubscriptionStatus.PAST_DUE, "STRIPE");
        when(subMapper.selectBySubscriptionNo("SUB_PD_NOINV")).thenReturn(pdNoInv);
        tx.fillLatestInvoiceIdIfAbsentTx("SUB_PD_NOINV", "in_fill_1");
        verify(subMapper).casFillLatestInvoiceIdIfAbsent("SUB_PD_NOINV", 1L, "in_fill_1");

        // terminateAllOnDowngradeInCurrentTx / archiveCanceledOnDowngradeInCurrentTx
        assertTrue(tx.terminateAllOnDowngradeInCurrentTx(null).isEmpty());
        when(subMapper.selectLifecycleManagedByTenantForUpdate(200L)).thenReturn(List.of());
        when(subMapper.selectLifecycleManagedByTenant(200L)).thenReturn(List.of());
        tx.archiveCanceledOnDowngradeInCurrentTx(200L);
        verify(subMapper).markCanceledExpiredByTenant(200L);

        BillingSubscriptionDO dgPd = sub("SUB_DG_PD", BillingSubscriptionStatus.PAST_DUE, "STRIPE");
        BillingSubscriptionDO dgPs = sub("SUB_DG_PS", BillingSubscriptionStatus.PENDING_SIGN, "ALIPAY");
        when(subMapper.selectLifecycleManagedByTenantForUpdate(300L)).thenReturn(List.of(dgPd, dgPs, f3));
        when(subMapper.casTransitionToStopped(eq("SUB_DG_PD"), eq("PAST_DUE"), eq(1L), eq("EXPIRED"),
                isNull(), eq("PAYMENT_RETRY_EXHAUSTED"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(1);
        when(subMapper.casTransitionToStopped(eq("SUB_DG_PS"), eq("PENDING_SIGN"), eq(1L), eq("SIGN_FAILED"),
                isNull(), eq("PLAN_EXPIRED_DOWNGRADED"), eq(NOW), eq(0), isNull(), isNull())).thenReturn(0);
        assertThrows(ServerException.class, () -> tx.terminateAllOnDowngradeInCurrentTx(300L));
    }

    private static TenantAccessPort.TenantSnapshot tenantSnap(Long tenantId) {
        return new TenantAccessPort.TenantSnapshot(
                tenantId, "团队", "TEAM", TenantPlanTier.STANDARD, 2L, 10L, 1, 600, 1000000, 1, 1, 1);
    }

    private static BillingSubscriptionDO sub(String subNo, BillingSubscriptionStatus status, String provider) {
        BillingSubscriptionDO s = new BillingSubscriptionDO();
        s.setId(1L);
        s.setSubscriptionNo(subNo);
        s.setTenantId(100L);
        s.setSubscriberUserId(10L);
        s.setPlanTier("STANDARD");
        s.setBillingCycle("MONTHLY");
        s.setProvider(provider);
        s.setCurrency("STRIPE".equals(provider) ? "USD" : "CNY");
        s.setRecurringAmountMinor("STRIPE".equals(provider) ? 4200L : 29900L);
        s.setStatus(status.name());
        s.setCycleSeq(1);
        s.setBillingAnchorDay(20);
        s.setRenewalAttemptCount(0);
        s.setVersion(1L);
        return s;
    }

    private static BillingOrderDO order(String orderNo, BillingOrderSource source, String provider) {
        BillingOrderDO o = new BillingOrderDO();
        o.setOrderNo(orderNo);
        o.setTenantId(100L);
        o.setOperatorId(10L);
        o.setOrderType(BillingOrderType.UPGRADE.name());
        o.setOrderSource(source.name());
        o.setTargetPlanTier("STANDARD");
        o.setBillingCycle("MONTHLY");
        o.setProvider(provider);
        o.setCurrency("STRIPE".equals(provider) ? "USD" : "CNY");
        o.setAmountMinor("STRIPE".equals(provider) ? 3696L : 26312L);
        o.setStatus(BillingOrderStatus.PENDING.name());
        o.setVersion(1L);
        return o;
    }
}
