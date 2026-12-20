package com.yonagi.verse.modules.billing.domain;

import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BillingSubscriptionSchedulePolicyTest {

    @Test
    void pricingPolicyComputesExactFirstMonth88PercentDiscount() {
        assertEquals(26312L, BillingPricingPolicy.resolveFirstMonthAutoRenewMinor(
                TenantPlanTier.STANDARD, BillingCurrency.CNY));
        assertEquals(87912L, BillingPricingPolicy.resolveFirstMonthAutoRenewMinor(
                TenantPlanTier.PREMIUM, BillingCurrency.CNY));
        assertEquals(3696L, BillingPricingPolicy.resolveFirstMonthAutoRenewMinor(
                TenantPlanTier.STANDARD, BillingCurrency.USD));
        assertEquals(12232L, BillingPricingPolicy.resolveFirstMonthAutoRenewMinor(
                TenantPlanTier.PREMIUM, BillingCurrency.USD));
        assertTrue(BillingPricingPolicy.buildAutoRenewOrderSubject(
                BillingOrderSource.AUTO_RENEW_INITIAL, BillingOrderType.UPGRADE,
                TenantPlanTier.STANDARD, true).contains("首月88折"));
        assertTrue(BillingPricingPolicy.buildAutoRenewOrderSubject(
                BillingOrderSource.AUTO_RENEW_CYCLE, BillingOrderType.RENEW,
                TenantPlanTier.PREMIUM, false).contains("自动续费"));
    }

    @Test
    void anchorDayAndAlipayExecuteDateHandleMonthEndAndLeapYear() {
        assertEquals(1, BillingSubscriptionSchedulePolicy.resolveAnchorDay(
                PaymentProviderType.ALIPAY, LocalDate.of(2026, 1, 1)));
        assertEquals(28, BillingSubscriptionSchedulePolicy.resolveAnchorDay(
                PaymentProviderType.ALIPAY, LocalDate.of(2026, 1, 28)));
        assertEquals(1, BillingSubscriptionSchedulePolicy.resolveAnchorDay(
                PaymentProviderType.ALIPAY, LocalDate.of(2026, 1, 29)));
        assertEquals(1, BillingSubscriptionSchedulePolicy.resolveAnchorDay(
                PaymentProviderType.ALIPAY, LocalDate.of(2026, 1, 31)));
        assertEquals(1, BillingSubscriptionSchedulePolicy.resolveAnchorDay(
                PaymentProviderType.ALIPAY, LocalDate.of(2028, 2, 29)));
        assertEquals(31, BillingSubscriptionSchedulePolicy.resolveAnchorDay(
                PaymentProviderType.STRIPE, LocalDate.of(2026, 1, 31)));

        // 支付宝 1-28 传当日，29-31 锚定次月 1 日（距当日 1-3 天 <= 5 天可立即首扣）
        assertEquals(LocalDate.of(2026, 1, 28),
                BillingSubscriptionSchedulePolicy.resolveAlipayInitialExecuteDate(LocalDate.of(2026, 1, 28)));
        assertEquals(LocalDate.of(2026, 2, 1),
                BillingSubscriptionSchedulePolicy.resolveAlipayInitialExecuteDate(LocalDate.of(2026, 1, 29)));
        assertEquals(LocalDate.of(2026, 2, 1),
                BillingSubscriptionSchedulePolicy.resolveAlipayInitialExecuteDate(LocalDate.of(2026, 1, 31)));
        assertEquals(LocalDate.of(2028, 3, 1),
                BillingSubscriptionSchedulePolicy.resolveAlipayInitialExecuteDate(LocalDate.of(2028, 2, 29)));
        assertEquals(LocalDate.of(2026, 5, 1),
                BillingSubscriptionSchedulePolicy.resolveAlipayInitialExecuteDate(LocalDate.of(2026, 4, 30)));

        // 首月激活后的下期扣款时刻固定 09:00
        assertEquals(LocalDateTime.of(2026, 2, 15, 9, 0),
                BillingSubscriptionSchedulePolicy.resolveAlipayNextBillingAfterInitial(LocalDate.of(2026, 1, 15)));
        assertEquals(LocalDateTime.of(2026, 3, 1, 9, 0),
                BillingSubscriptionSchedulePolicy.resolveAlipayNextBillingAfterInitial(LocalDate.of(2026, 1, 30)));

        // 凌晨 00:30 签约与月底签约权威到期时间 >= nextBillingAt，杜绝早降级
        LocalDateTime morningNatural = LocalDateTime.of(2026, 2, 15, 0, 30);
        LocalDateTime morningNextBilling = LocalDateTime.of(2026, 2, 15, 9, 0);
        assertEquals(morningNextBilling, BillingSubscriptionSchedulePolicy.resolveAlipayAuthoritativeExpireAt(
                morningNatural, morningNextBilling));
    }

    @Test
    void retrySlotsGracePeriodAndPreRenewalNoticeSchedules() {
        // B-01：全部取消来源枚举长度必须落在 t_billing_subscription.cancel_source VARCHAR(64) 以内
        for (BillingSubscriptionCancelSource source : BillingSubscriptionCancelSource.values()) {
            assertTrue(source.name().length() <= 64, "cancel_source too long: " + source.name());
        }
        assertTrue(BillingSubscriptionCancelSource.SUBSCRIBER_INELIGIBLE_AT_ACTIVATION.name().length() > 32);
        assertEquals(BillingSubscriptionCancelSource.PLAN_EXPIRED_DOWNGRADED,
                BillingSubscriptionCancelSource.fromCode("PLAN_EXPIRED_DOWNGRADED"));

        // I-12：支付宝 09:00 / 21:00 白天双槽位且强制至少间隔 11.5h，杜绝 08:59 / 20:59 紧贴下一槽位违背 12h 间隔
        assertEquals(LocalDateTime.of(2026, 2, 1, 21, 0),
                BillingSubscriptionSchedulePolicy.computeNextRetryAt(
                        PaymentProviderType.ALIPAY, LocalDateTime.of(2026, 2, 1, 2, 30), 12));
        assertEquals(LocalDateTime.of(2026, 2, 1, 21, 0),
                BillingSubscriptionSchedulePolicy.computeNextRetryAt(
                        PaymentProviderType.ALIPAY, LocalDateTime.of(2026, 2, 1, 8, 59), 12));
        assertEquals(LocalDateTime.of(2026, 2, 1, 21, 0),
                BillingSubscriptionSchedulePolicy.computeNextRetryAt(
                        PaymentProviderType.ALIPAY, LocalDateTime.of(2026, 2, 1, 9, 15), 12));
        assertEquals(LocalDateTime.of(2026, 2, 2, 9, 0),
                BillingSubscriptionSchedulePolicy.computeNextRetryAt(
                        PaymentProviderType.ALIPAY, LocalDateTime.of(2026, 2, 1, 20, 59), 12));
        assertEquals(LocalDateTime.of(2026, 2, 2, 9, 0),
                BillingSubscriptionSchedulePolicy.computeNextRetryAt(
                        PaymentProviderType.ALIPAY, LocalDateTime.of(2026, 2, 1, 21, 5), 12));

        // Stripe 严格 +12h
        assertEquals(LocalDateTime.of(2026, 2, 1, 14, 30),
                BillingSubscriptionSchedulePolicy.computeNextRetryAt(
                        PaymentProviderType.STRIPE, LocalDateTime.of(2026, 2, 1, 2, 30), 12));

        // 宽限期 6 次 vs 72h 先到者生效
        LocalDateTime graceUntil = LocalDateTime.of(2026, 2, 4, 9, 0);
        assertFalse(BillingSubscriptionSchedulePolicy.isGracePeriodExhausted(
                5, 6, graceUntil, LocalDateTime.of(2026, 2, 4, 8, 59)));
        assertTrue(BillingSubscriptionSchedulePolicy.isGracePeriodExhausted(
                6, 6, graceUntil, LocalDateTime.of(2026, 2, 3, 9, 0)));
        assertTrue(BillingSubscriptionSchedulePolicy.isGracePeriodExhausted(
                3, 6, graceUntil, LocalDateTime.of(2026, 2, 4, 9, 0)));

        // T-7 / T-3 固定北京时间 10:00，T-3 夜间停机恢复顺延 09:00
        LocalDateTime billingAt = LocalDateTime.of(2026, 3, 1, 23, 30);
        BillingSubscriptionSchedulePolicy.NoticeSchedule initNotice =
                BillingSubscriptionSchedulePolicy.computeInitialNoticeSchedule(
                        billingAt, LocalDateTime.of(2026, 2, 1, 23, 30));
        assertEquals("T7", initNotice.stage());
        assertEquals(LocalDateTime.of(2026, 2, 22, 10, 0), initNotice.triggerAt());

        BillingSubscriptionSchedulePolicy.NoticeSchedule afterT7 =
                BillingSubscriptionSchedulePolicy.computeNextNoticeAfterT7(
                        billingAt, LocalDateTime.of(2026, 2, 22, 10, 1));
        assertEquals("T3", afterT7.stage());
        assertEquals(LocalDateTime.of(2026, 2, 26, 10, 0), afterT7.triggerAt());

        assertFalse(BillingSubscriptionSchedulePolicy.isWithinT3DaytimeWindow(
                LocalDateTime.of(2026, 2, 26, 2, 0)));
        assertEquals(LocalDateTime.of(2026, 2, 26, 9, 0),
                BillingSubscriptionSchedulePolicy.deferT3ToDaytime(LocalDateTime.of(2026, 2, 26, 2, 0)));
        assertEquals(LocalDateTime.of(2026, 2, 27, 9, 0),
                BillingSubscriptionSchedulePolicy.deferT3ToDaytime(LocalDateTime.of(2026, 2, 26, 22, 0)));

        // 7 天续费转自动续费窗
        LocalDateTime now = LocalDateTime.of(2026, 2, 1, 10, 0);
        assertTrue(BillingSubscriptionSchedulePolicy.isWithinAutoRenewEarlyWindow(
                now.plusDays(7), now, 7));
        assertFalse(BillingSubscriptionSchedulePolicy.isWithinAutoRenewEarlyWindow(
                now.plusDays(8), now, 7));
        assertTrue(BillingSubscriptionSchedulePolicy.isWithinAutoRenewEarlyWindow(null, now, 7));

        assertEquals("2月1日", BillingSubscriptionSchedulePolicy.formatChineseMonthDay(now));
        assertEquals("", BillingSubscriptionSchedulePolicy.formatChineseMonthDay(null));
        assertNull(BillingSubscriptionSchedulePolicy.computeInitialNoticeSchedule(now, now).stage());
        assertNull(BillingSubscriptionSchedulePolicy.computeInitialNoticeSchedule(null, now).stage());
        assertNull(BillingSubscriptionSchedulePolicy.computeNextNoticeAfterT7(null, now).stage());
        assertNull(BillingSubscriptionSchedulePolicy.computeNextNoticeAfterT7(now, now).stage());

        // 跳过 T-7 仅剩 T-3 窗口以及都已过窗口
        BillingSubscriptionSchedulePolicy.NoticeSchedule onlyT3 =
                BillingSubscriptionSchedulePolicy.computeInitialNoticeSchedule(
                        LocalDateTime.of(2026, 3, 10, 9, 0), LocalDateTime.of(2026, 3, 5, 10, 0));
        assertEquals("T3", onlyT3.stage());
        assertNull(BillingSubscriptionSchedulePolicy.computeInitialNoticeSchedule(
                LocalDateTime.of(2026, 3, 10, 9, 0), LocalDateTime.of(2026, 3, 8, 10, 0)).stage());

        // 白天窗与顺延边界
        assertTrue(BillingSubscriptionSchedulePolicy.isWithinAlipayDaytimeWindow(LocalDateTime.of(2026, 2, 1, 8, 0)));
        assertFalse(BillingSubscriptionSchedulePolicy.isWithinAlipayDaytimeWindow(LocalDateTime.of(2026, 2, 1, 7, 59)));
        assertFalse(BillingSubscriptionSchedulePolicy.isWithinAlipayDaytimeWindow(
                LocalDateTime.of(2026, 2, 1, 21, 31)));
        assertTrue(BillingSubscriptionSchedulePolicy.isWithinT3DaytimeWindow(LocalDateTime.of(2026, 2, 1, 10, 0)));
        assertEquals(LocalDateTime.of(2026, 2, 1, 10, 0),
                BillingSubscriptionSchedulePolicy.deferT3ToDaytime(LocalDateTime.of(2026, 2, 1, 10, 0)));
        assertEquals(LocalDateTime.of(2026, 2, 2, 9, 0),
                BillingSubscriptionSchedulePolicy.computeNextRetryAt(
                        PaymentProviderType.ALIPAY, LocalDateTime.of(2026, 2, 1, 15, 0), 12));
        assertEquals(LocalDateTime.of(2026, 2, 15, 10, 0),
                BillingSubscriptionSchedulePolicy.resolveAlipayAuthoritativeExpireAt(
                        LocalDateTime.of(2026, 2, 15, 10, 0), null));
        assertEquals(LocalDateTime.of(2026, 2, 15, 9, 0),
                BillingSubscriptionSchedulePolicy.resolveAlipayAuthoritativeExpireAt(
                        null, LocalDateTime.of(2026, 2, 15, 9, 0)));
        assertEquals(LocalDateTime.of(2026, 2, 15, 12, 0),
                BillingSubscriptionSchedulePolicy.resolveAlipayAuthoritativeExpireAt(
                        LocalDateTime.of(2026, 2, 15, 12, 0), LocalDateTime.of(2026, 2, 15, 9, 0)));
        assertFalse(BillingSubscriptionSchedulePolicy.isGracePeriodExhausted(1, 6, null, now));

        // 领域枚举与定价兼容分支
        assertTrue(BillingPricingPolicy.buildAutoRenewOrderSubject(
                BillingOrderSource.AUTO_RENEW_INITIAL, BillingOrderType.RENEW,
                TenantPlanTier.STANDARD, false).contains("续费"));
        BillingPricingPolicy.PriceQuote compatQuote = new BillingPricingPolicy.PriceQuote(
                TenantPlanTier.STANDARD, BillingCurrency.USD, 4200L, 39900L);
        assertEquals(3696L, compatQuote.firstMonthAutoRenewMinor());
        assertNull(BillingSubscriptionStatus.fromCode(null));
        assertNull(BillingSubscriptionStatus.fromCode("UNKNOWN"));
        assertTrue(BillingSubscriptionStatus.ACTIVE.occupiesActiveTenantSlot());
        assertTrue(BillingSubscriptionStatus.PAST_DUE.occupiesActiveTenantSlot());
        assertFalse(BillingSubscriptionStatus.EXPIRED.occupiesActiveTenantSlot());
        assertFalse(BillingSubscriptionStatus.PENDING_SIGN.isTerminal());
        assertTrue(BillingSubscriptionStatus.EXPIRED.isTerminal());
        assertEquals(BillingRemoteUnbindMode.IMMEDIATE, BillingRemoteUnbindMode.fromCodeOrImmediate(null));
        assertEquals(BillingRemoteUnbindMode.IMMEDIATE, BillingRemoteUnbindMode.fromCodeOrImmediate("BAD"));
        assertEquals(BillingRemoteUnbindMode.AT_PERIOD_END,
                BillingRemoteUnbindMode.fromCodeOrImmediate("at_period_end"));
        assertNull(BillingSubscriptionCancelSource.fromCode(null));
        assertNull(BillingSubscriptionCancelSource.fromCode("BAD"));
        assertEquals(BillingOrderSource.MANUAL, BillingOrderSource.fromCodeOrManual(null));
        assertNull(BillingOrderSource.fromCodeOrManual("UNKNOWN"));
        assertEquals(BillingOrderSource.AUTO_RENEW_CYCLE, BillingOrderSource.fromCodeOrManual("auto_renew_cycle"));
    }
}
