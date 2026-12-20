package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingCycle;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionWebhookData;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingWebhookEventDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingPromoUsageMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingWebhookEventMapper;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 覆盖 {@link BillingOrderTxService} 自动续费首单建单、订阅协议回调、绑定协议与僵尸解约分支。
 */
class BillingOrderTxAutoRenewTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private BillingOrderMapper orderMapper;
    private BillingWebhookEventMapper webhookEventMapper;
    private BillingRefundMapper refundMapper;
    private BillingSubscriptionMapper subscriptionMapper;
    private BillingPromoUsageMapper promoUsageMapper;
    private TenantAccessPort tenantAccess;
    private TenantPlanFulfillmentPort tenantFulfillmentPort;
    private UserDirectoryPort userDirectory;
    private BillingProperties properties;
    private BillingOrderTxService txService;

    @BeforeEach
    void setUp() {
        orderMapper = mock(BillingOrderMapper.class);
        webhookEventMapper = mock(BillingWebhookEventMapper.class);
        refundMapper = mock(BillingRefundMapper.class);
        subscriptionMapper = mock(BillingSubscriptionMapper.class);
        promoUsageMapper = mock(BillingPromoUsageMapper.class);
        tenantAccess = mock(TenantAccessPort.class);
        tenantFulfillmentPort = mock(TenantPlanFulfillmentPort.class);
        userDirectory = mock(UserDirectoryPort.class);
        properties = new BillingProperties();
        txService = new BillingOrderTxService(
                tenantAccess, orderMapper, webhookEventMapper, refundMapper, properties,
                new SimpleMeterRegistry(), subscriptionMapper, promoUsageMapper,
                tenantFulfillmentPort, userDirectory);
    }

    @Test
    void createInitOrderCoversAutoRenewGuardsAndPendingSubscriptionConflict() {
        UserContext actor = new UserContext().setUserId(10L).setCurrentTenantId(100L).setRole("ADMIN");
        TenantAccessPort.TenantSnapshot stdTenant = new TenantAccessPort.TenantSnapshot(
                100L, "Team", "TEAM", TenantPlanTier.STANDARD, 2L, 10L, 1, 600, 1000000, 1, 1, 1);
        when(tenantAccess.requireContext(actor, 100L)).thenReturn(stdTenant);
        when(tenantAccess.lockActiveTenantForShare(100L)).thenReturn(stdTenant);

        // 1. autoRenew 路径下用户已被注销/锁定失败 -> BILLING_INVALID_REQUEST
        when(userDirectory.lockActiveUserForShare(10L)).thenReturn(Optional.empty());
        assertEquals(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(),
                assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                        actor, 100L, BillingOrderType.RENEW, TenantPlanTier.STANDARD,
                        BillingCycle.MONTHLY, PaymentProviderType.STRIPE, BillingCurrency.USD,
                        2L, "req-user-gone", true)).getErrorCode());

        // 2. RENEW + autoRenew 距到期超过 7 天 -> BILLING_AUTO_RENEW_RENEW_TOO_EARLY
        UserDirectoryPort.UserProfileView profile = new UserDirectoryPort.UserProfileView(
                10L, "admin", "Admin", null, 1, 0, 100L);
        when(userDirectory.lockActiveUserForShare(10L)).thenReturn(Optional.of(profile));
        when(tenantFulfillmentPort.findPlanExpireAt(100L)).thenReturn(LocalDateTime.now(SHANGHAI).plusDays(15));
        assertEquals(BillingErrorCodeEnum.BILLING_AUTO_RENEW_RENEW_TOO_EARLY.code(),
                assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                        actor, 100L, BillingOrderType.RENEW, TenantPlanTier.STANDARD,
                        BillingCycle.MONTHLY, PaymentProviderType.STRIPE, BillingCurrency.USD,
                        2L, "req-too-early", true)).getErrorCode());

        // 3. ACTIVE 自动续费生效期间禁止单次手工续费 -> BILLING_MANUAL_RENEW_BLOCKED_BY_AUTO_RENEW
        BillingSubscriptionDO activeSub = new BillingSubscriptionDO();
        activeSub.setSubscriptionNo("SUB_ACT");
        activeSub.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        activeSub.setPlanTier("STANDARD");
        when(subscriptionMapper.selectActiveByTenant(100L)).thenReturn(activeSub);
        assertEquals(BillingErrorCodeEnum.BILLING_MANUAL_RENEW_BLOCKED_BY_AUTO_RENEW.code(),
                assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                        actor, 100L, BillingOrderType.RENEW, TenantPlanTier.STANDARD,
                        BillingCycle.MONTHLY, PaymentProviderType.STRIPE, BillingCurrency.USD,
                        2L, "req-manual-blocked", false)).getErrorCode());

        // 4. 同档位已有订阅再次开 autoRenew -> BILLING_SUBSCRIPTION_ALREADY_ACTIVE
        assertEquals(BillingErrorCodeEnum.BILLING_SUBSCRIPTION_ALREADY_ACTIVE.code(),
                assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                        actor, 100L, BillingOrderType.RENEW, TenantPlanTier.STANDARD,
                        BillingCycle.MONTHLY, PaymentProviderType.STRIPE, BillingCurrency.USD,
                        2L, "req-already-sub", true)).getErrorCode());

        // 5. insertPendingSubscription 唯一键冲突 -> ServerException（回滚整事务防孤儿单）
        when(subscriptionMapper.selectActiveByTenant(100L)).thenReturn(null);
        when(tenantFulfillmentPort.findPlanExpireAt(100L)).thenReturn(LocalDateTime.now(SHANGHAI).plusDays(3));
        when(promoUsageMapper.countByTenantTierPromo(anyLong(), anyString(), anyString())).thenReturn(1);
        when(subscriptionMapper.selectLatestCustomerIdByTenantAndSubscriber(100L, 10L, "STRIPE"))
                .thenReturn("cus_reuse");
        doThrow(new DuplicateKeyException("uk_sub_no")).when(subscriptionMapper)
                .insert(any(BillingSubscriptionDO.class));
        assertThrows(ServerException.class, () -> txService.createInitOrderTx(
                actor, 100L, BillingOrderType.RENEW, TenantPlanTier.STANDARD,
                BillingCycle.MONTHLY, PaymentProviderType.STRIPE, BillingCurrency.USD,
                2L, "req-sub-dup", true));

        // 6. 幂等重放但 orderSource 不一致（MANUAL vs AUTO_RENEW_INITIAL）-> BILLING_IDEMPOTENCY_CONFLICT
        BillingOrderDO existingManual = sampleOrder("BO_MAN", BillingOrderSource.MANUAL, "STRIPE");
        existingManual.setOrderType(BillingOrderType.RENEW.name());
        existingManual.setExpectedPlanVersion(2L);
        when(orderMapper.selectByTenantAndClientRequestId(100L, "req-mismatch-src")).thenReturn(existingManual);
        assertEquals(BillingErrorCodeEnum.BILLING_IDEMPOTENCY_CONFLICT.code(),
                assertThrows(ClientException.class, () -> txService.createInitOrderTx(
                        actor, 100L, BillingOrderType.RENEW, TenantPlanTier.STANDARD,
                        BillingCycle.MONTHLY, PaymentProviderType.STRIPE, BillingCurrency.USD,
                        2L, "req-mismatch-src", true)).getErrorCode());
    }

    @Test
    void webhookAndSyncTxCoverSubscriptionProtocolBindAgreementAndZombieUnbind() {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);

        // 1. markWebhookEventProcessedTx
        txService.markWebhookEventProcessedTx(null, "BO_1", "ok");
        verify(webhookEventMapper, never()).updateProcessStatus(any(), any(), any(), any(), any());
        txService.markWebhookEventProcessedTx(99L, "BO_1", "processed");
        verify(webhookEventMapper).updateProcessStatus(eq(99L), eq("PROCESSED"), eq("BO_1"), eq("processed"), any());

        // 2. recordWebhookAndApplyTx：订阅协议事件（首次 -> SUBSCRIPTION_EVENT；已处理 -> DUPLICATE_DONE）
        when(webhookEventMapper.insert(any(BillingWebhookEventDO.class))).thenAnswer(inv -> {
            BillingWebhookEventDO row = inv.getArgument(0);
            row.setId(10L);
            return 1;
        });
        GatewayWebhookEvent subSigned = new GatewayWebhookEvent(
                "evt_sign_1", "dut_user_sign", GatewayWebhookAction.SUBSCRIPTION_SIGNED,
                null, null, null, null, null, null, "{}",
                new GatewaySubscriptionWebhookData("SUB_1", "AGR_1", "2088", null, null,
                        null, null, null, null, null, null));
        BillingOrderTxService.WebhookTxResult subRes =
                txService.recordWebhookAndApplyTx(PaymentProviderType.ALIPAY, subSigned, "digest1");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.SUBSCRIPTION_EVENT, subRes.outcome());

        BillingWebhookEventDO doneRow = new BillingWebhookEventDO();
        doneRow.setId(11L);
        doneRow.setProcessStatus("PROCESSED");
        doThrow(new DuplicateKeyException("dup")).when(webhookEventMapper).insert(any(BillingWebhookEventDO.class));
        when(webhookEventMapper.selectByProviderAndEventId("ALIPAY", "evt_sign_dup")).thenReturn(doneRow);
        GatewayWebhookEvent subDup = new GatewayWebhookEvent(
                "evt_sign_dup", "dut_user_unsign", GatewayWebhookAction.SUBSCRIPTION_DELETED,
                null, null, null, null, null, null, "{}", null);
        assertEquals(BillingOrderTxService.WebhookTxOutcome.DUPLICATE_DONE,
                txService.recordWebhookAndApplyTx(PaymentProviderType.ALIPAY, subDup, "digest2").outcome());

        // 3. CLOSED 回调关闭 AUTO_RENEW_INITIAL 首单 -> 联动将 PENDING_SIGN 置为 SIGN_FAILED 并返回解约号
        BillingWebhookEventDO recRow = new BillingWebhookEventDO();
        recRow.setId(12L);
        recRow.setProcessStatus("RECEIVED");
        when(webhookEventMapper.selectByProviderAndEventId("STRIPE", "evt_closed_1")).thenReturn(recRow);
        BillingOrderDO initOrd = sampleOrder("BO_INIT_CL", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        initOrd.setSubscriptionNo("SUB_INIT_CL");
        when(orderMapper.selectByOrderNo("BO_INIT_CL")).thenReturn(initOrd);
        when(orderMapper.casMarkClosed(eq("BO_INIT_CL"), eq("PENDING"), eq(1L),
                eq("FAILED"), anyString(), any(), isNull())).thenReturn(1);
        BillingSubscriptionDO pendingSub = sampleSub("SUB_INIT_CL", BillingSubscriptionStatus.PENDING_SIGN, "STRIPE");
        when(subscriptionMapper.selectBySubscriptionNo("SUB_INIT_CL")).thenReturn(pendingSub);
        when(subscriptionMapper.casTransitionToStopped(eq("SUB_INIT_CL"), eq("PENDING_SIGN"), eq(1L),
                eq("SIGN_FAILED"), eq("sub_cl_1"), eq("INITIAL_SIGN_FAILED"), any(), eq(1), eq("IMMEDIATE"), any()))
                .thenReturn(1);
        GatewayWebhookEvent closedEvt = new GatewayWebhookEvent(
                "evt_closed_1", "checkout.session.expired", GatewayWebhookAction.CLOSED,
                "BO_INIT_CL", "cs_cl", null, null, null, null, "{}",
                new GatewaySubscriptionWebhookData("SUB_INIT_CL", "sub_cl_1", null, null, null,
                        null, null, null, null, null, null));
        BillingOrderTxService.WebhookTxResult closedRes =
                txService.recordWebhookAndApplyTx(PaymentProviderType.STRIPE, closedEvt, "d3");
        assertTrue(closedRes.closedTransitioned());
        assertEquals("SUB_INIT_CL", closedRes.unbindSubscriptionNo());

        // 4. PAID 回调成功入账：补写 providerInvoiceId 并绑定 providerSubscriptionId/CustomerId
        when(webhookEventMapper.selectByProviderAndEventId("STRIPE", "evt_paid_1")).thenReturn(recRow);
        BillingOrderDO paidTarget = sampleOrder("BO_PAID_1", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        paidTarget.setSubscriptionNo("SUB_PAID_1");
        BillingOrderDO paidAfter = sampleOrder("BO_PAID_1", BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        paidAfter.setSubscriptionNo("SUB_PAID_1");
        paidAfter.setStatus(BillingOrderStatus.PAID.name());
        when(orderMapper.selectByOrderNo("BO_PAID_1")).thenReturn(paidTarget, paidAfter);
        when(orderMapper.casMarkPaid(eq("BO_PAID_1"), eq("PENDING"), eq(1L),
                eq("pi_1"), eq(3696L), any(), any())).thenReturn(1);
        BillingSubscriptionDO subBind = sampleSub("SUB_PAID_1", BillingSubscriptionStatus.PENDING_SIGN, "STRIPE");
        when(subscriptionMapper.selectBySubscriptionNoForUpdate("SUB_PAID_1")).thenReturn(subBind);
        GatewayWebhookEvent paidEvt = new GatewayWebhookEvent(
                "evt_paid_1", "checkout.session.completed", GatewayWebhookAction.PAID,
                "BO_PAID_1", "cs_1", "pi_1", 3696L, "USD", now, "{}",
                new GatewaySubscriptionWebhookData("SUB_PAID_1", "sub_paid_1", "cus_paid_1", "in_paid_1",
                        null, null, null, null, null, null, null));
        BillingOrderTxService.WebhookTxResult paidRes =
                txService.recordWebhookAndApplyTx(PaymentProviderType.STRIPE, paidEvt, "d4");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.READY_FOR_FULFILLMENT, paidRes.outcome());
        verify(orderMapper).fillProviderInvoiceIdIfAbsent("BO_PAID_1", "in_paid_1");
        verify(subscriptionMapper).casBindProviderAgreement("SUB_PAID_1", 1L, "sub_paid_1", "cus_paid_1");

        // 5. PAID 金额不匹配触发退款 + 封杀僵尸订阅（分别覆盖 PENDING_SIGN / ACTIVE / EXPIRED 三类状态）
        testZombieUnbindForStatus(BillingSubscriptionStatus.PENDING_SIGN, "SUB_Z1", "BO_Z1", "evt_z1", "SIGN_FAILED");
        testZombieUnbindForStatus(BillingSubscriptionStatus.ACTIVE, "SUB_Z2", "BO_Z2", "evt_z2", "EXPIRED");
        testZombieUnbindForStatus(BillingSubscriptionStatus.EXPIRED, "SUB_Z3", "BO_Z3", "evt_z3", null);

        // 6. applySyncPaidTx：casMarkPaid 命中 DuplicateKeyException -> 转 DUPLICATE_CYCLE_OR_TRADE 退款审计
        BillingOrderDO dupOrd = sampleOrder("BO_DUP", BillingOrderSource.AUTO_RENEW_CYCLE, "ALIPAY");
        dupOrd.setAmountMinor(29900L);
        dupOrd.setCurrency("CNY");
        dupOrd.setSubscriptionNo("SUB_DUP");
        dupOrd.setCycleSeq(2);
        BillingOrderDO dupRefundOrd = sampleOrder("BO_DUP", BillingOrderSource.AUTO_RENEW_CYCLE, "ALIPAY");
        dupRefundOrd.setStatus(BillingOrderStatus.REFUNDING.name());
        dupRefundOrd.setSubscriptionNo("SUB_DUP");
        when(orderMapper.selectByOrderNo("BO_DUP")).thenReturn(dupOrd, dupRefundOrd);
        when(orderMapper.casMarkPaid(eq("BO_DUP"), eq("PENDING"), eq(1L), eq("tr_dup"), eq(29900L), any(), any()))
                .thenThrow(new DuplicateKeyException("uk_sub_cycle_settled"));
        when(orderMapper.casMarkRefundState(eq("BO_DUP"), eq("PENDING"), eq(1L),
                eq("REFUNDING"), eq("DUPLICATE_CYCLE_OR_TRADE"), eq("tr_dup"), eq(29900L), any()))
                .thenReturn(1);
        GatewayOrderQueryResult qPaid = new GatewayOrderQueryResult(
                GatewayPaymentState.PAID, "tr_dup", 29900L, "CNY", now, "TRADE_SUCCESS",
                null, null, "in_sync_1", null, null);
        BillingOrderTxService.PaymentApplyResult dupApply =
                txService.applySyncPaidTx("BO_DUP", PaymentProviderType.ALIPAY, qPaid);
        assertEquals(BillingOrderTxService.PaymentApplyOutcome.REFUND_REQUIRED, dupApply.outcome());
        verify(orderMapper).fillProviderInvoiceIdIfAbsent("BO_DUP", "in_sync_1");

        // 7. 兼容重载构造器
        assertNull(BillingOrderTxService.WebhookTxResult.completedNoFulfill(1L, dupOrd).unbindSubscriptionNo());
        assertFalse(BillingOrderTxService.WebhookTxResult.completedNoFulfill(1L, dupOrd, "SUB_U").closedTransitioned());
    }

    private void testZombieUnbindForStatus(BillingSubscriptionStatus subStatus,
                                           String subNo,
                                           String orderNo,
                                           String eventId,
                                           String expectedTargetStatus) {
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        BillingWebhookEventDO recRow = new BillingWebhookEventDO();
        recRow.setId(20L);
        recRow.setProcessStatus("RECEIVED");
        when(webhookEventMapper.selectByProviderAndEventId("STRIPE", eventId)).thenReturn(recRow);
        BillingOrderDO ord = sampleOrder(orderNo, BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        ord.setSubscriptionNo(subNo);
        BillingOrderDO ordAfter = sampleOrder(orderNo, BillingOrderSource.AUTO_RENEW_INITIAL, "STRIPE");
        ordAfter.setSubscriptionNo(subNo);
        ordAfter.setStatus(BillingOrderStatus.REFUNDING.name());
        when(orderMapper.selectByOrderNo(orderNo)).thenReturn(ord, ordAfter);
        when(orderMapper.casMarkRefundState(eq(orderNo), eq("PENDING"), eq(1L),
                eq("REFUNDING"), eq("AMOUNT_OR_CURRENCY_MISMATCH"), eq("pi_bad"), eq(9999L), any()))
                .thenReturn(1);
        BillingSubscriptionDO sub = sampleSub(subNo, subStatus, "STRIPE");
        sub.setProviderSubscriptionId("sub_" + subNo);
        when(subscriptionMapper.selectBySubscriptionNoForUpdate(subNo)).thenReturn(sub);

        GatewayWebhookEvent badEvt = new GatewayWebhookEvent(
                eventId, "checkout.session.completed", GatewayWebhookAction.PAID,
                orderNo, "cs_z", "pi_bad", 9999L, "USD", now, "{}", null);
        BillingOrderTxService.WebhookTxResult res =
                txService.recordWebhookAndApplyTx(PaymentProviderType.STRIPE, badEvt, "dz");
        assertEquals(BillingOrderTxService.WebhookTxOutcome.REFUND_REQUIRED, res.outcome());
        assertEquals(subNo, res.unbindSubscriptionNo());
        if (expectedTargetStatus != null) {
            verify(subscriptionMapper).casTransitionToStopped(eq(subNo), eq(subStatus.name()), eq(1L),
                    eq(expectedTargetStatus), eq("sub_" + subNo), eq("INITIAL_SIGN_FAILED"),
                    any(), eq(1), eq("IMMEDIATE"), any());
        } else {
            verify(subscriptionMapper).casEnqueueRemoteUnbind(eq(subNo), eq(1L), eq("sub_" + subNo), any());
        }
    }

    private static BillingOrderDO sampleOrder(String orderNo, BillingOrderSource source, String provider) {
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
        o.setExpiresAt(LocalDateTime.now(SHANGHAI).plusMinutes(20));
        o.setVersion(1L);
        return o;
    }

    private static BillingSubscriptionDO sampleSub(String subNo, BillingSubscriptionStatus status, String provider) {
        BillingSubscriptionDO s = new BillingSubscriptionDO();
        s.setSubscriptionNo(subNo);
        s.setTenantId(100L);
        s.setProvider(provider);
        s.setStatus(status.name());
        s.setVersion(1L);
        return s;
    }
}
