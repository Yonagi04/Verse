package com.yonagi.verse.modules.billing.domain;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

/**
 * 月付自动续费日历锚定、白天扣款窗、3 天宽限期 12h 重试与 T-7/T-3 提醒时间策略（纯无状态领域规则）。
 *
 * <p>全部时间严格基于北京时间（{@code Asia/Shanghai}）与 {@code java.time} 日历运算，不硬编码 30/365 天。</p>
 */
public final class BillingSubscriptionSchedulePolicy {

    /** 自动续费 T-7 站内信提前天数。 */
    public static final int REMIND_BEFORE_DAYS_WEEK = 7;

    /** 自动续费 T-3 邮件+短信提前天数。 */
    public static final int REMIND_BEFORE_DAYS_THREE = 3;

    /** 提醒阶段编码：扣款日前 7 天站内信。 */
    public static final String NOTICE_STAGE_T7 = "T7";

    /** 提醒阶段编码：扣款日前 3 天邮件+短信。 */
    public static final String NOTICE_STAGE_T3 = "T3";

    /** 默认宽限期小时数（3 天）。 */
    public static final int DEFAULT_GRACE_HOURS = 72;

    /** 默认重试间隔小时数（每天 2 次，间隔 12h）。 */
    public static final int DEFAULT_RETRY_INTERVAL_HOURS = 12;

    /** 默认最大扣款尝试总次数（含首次扣款失败）。 */
    public static final int DEFAULT_MAX_ATTEMPTS = 6;

    /** 固定续费前提醒发送时刻（北京时间 10:00）。 */
    public static final LocalTime NOTICE_SEND_TIME = LocalTime.of(10, 0);

    /** 支付宝白天允许主动代扣起始时刻（08:00）。 */
    public static final LocalTime ALIPAY_DAYTIME_START = LocalTime.of(8, 0);

    /** 支付宝白天允许主动代扣结束时刻（21:30，覆盖 21:00 槽位与执行余量）。 */
    public static final LocalTime ALIPAY_DAYTIME_END = LocalTime.of(21, 30);

    /** 支付宝固定上午代扣槽位（09:00）。 */
    public static final LocalTime ALIPAY_MORNING_SLOT = LocalTime.of(9, 0);

    /** 支付宝固定晚间代扣槽位（21:00，与 09:00 精确间隔 12 小时）。 */
    public static final LocalTime ALIPAY_EVENING_SLOT = LocalTime.of(21, 0);

    /** T-3 故障恢复后白天短信允许起始时刻（09:00）。 */
    public static final LocalTime T3_DAYTIME_START = LocalTime.of(9, 0);

    /** T-3 故障恢复后白天短信允许结束时刻（21:00）。 */
    public static final LocalTime T3_DAYTIME_END = LocalTime.of(21, 0);

    private static final int ALIPAY_MAX_MONTH_DAY = 28;

    private BillingSubscriptionSchedulePolicy() {
    }

    /**
     * 计算签约锚定扣款日（Stripe 保持 1–31 日；支付宝 29/30/31 日锚定为 1 日）。
     */
    public static int resolveAnchorDay(PaymentProviderType provider, LocalDate signDate) {
        int day = signDate.getDayOfMonth();
        if (provider == PaymentProviderType.ALIPAY && day > ALIPAY_MAX_MONTH_DAY) {
            return 1;
        }
        return day;
    }

    /**
     * 计算支付宝独立签约（{@code SIGN_THEN_PAY}）传入 {@code PeriodRuleParams.execute_time} 的首次扣款日：
     * 1–28 日传签约当日；29–31 日传次月 1 日（距当日仅 1–3 天 ≤ 5 天，满足支付宝前 5 天扣款窗可立即首扣）。
     */
    public static LocalDate resolveAlipayInitialExecuteDate(LocalDate signDate) {
        if (signDate.getDayOfMonth() <= ALIPAY_MAX_MONTH_DAY) {
            return signDate;
        }
        return signDate.plusMonths(1).withDayOfMonth(1);
    }

    /**
     * 计算支付宝首月激活后的下一次自动扣款时刻（统一落在 09:00 白天窗口）：
     * 1–28 日签约 → 次月同日 09:00；29–31 日签约（首期锚定次月 1 日）→ 再下月 1 日 09:00。
     */
    public static LocalDateTime resolveAlipayNextBillingAfterInitial(LocalDate signDate) {
        LocalDate initialExecuteDate = resolveAlipayInitialExecuteDate(signDate);
        return initialExecuteDate.plusMonths(1).atTime(ALIPAY_MORNING_SLOT);
    }

    /**
     * 计算支付宝完成当期续费后的下一周期扣款时刻（严格维持 {@code anchorDay} 且落在 09:00）。
     */
    public static LocalDateTime resolveAlipayNextBillingAfterCycle(LocalDateTime currentPeriodEnd, int anchorDay) {
        int safeDay = Math.min(Math.max(1, anchorDay), ALIPAY_MAX_MONTH_DAY);
        LocalDate nextMonth = currentPeriodEnd.toLocalDate().plusMonths(1);
        return nextMonth.withDayOfMonth(Math.min(safeDay, nextMonth.lengthOfMonth())).atTime(ALIPAY_MORNING_SLOT);
    }

    /**
     * 计算支付宝自动续费的权威租户到期时间：取自然月顺延与下期扣款时刻的较大值，
     * 保证凌晨（00:00–08:45）签约或月底（29–31 日）签约时 {@code plan_expire_at >= next_billing_at} 恒成立。
     */
    public static LocalDateTime resolveAlipayAuthoritativeExpireAt(LocalDateTime naturalExpireAt,
                                                                   LocalDateTime nextBillingAt) {
        if (naturalExpireAt == null) {
            return nextBillingAt;
        }
        if (nextBillingAt == null) {
            return naturalExpireAt;
        }
        return nextBillingAt.isAfter(naturalExpireAt) ? nextBillingAt : naturalExpireAt;
    }

    /**
     * 判断当前北京时间是否处于支付宝允许主动代扣的白天窗口（08:00–21:30）。
     */
    public static boolean isWithinAlipayDaytimeWindow(LocalDateTime now) {
        LocalTime time = now.toLocalTime();
        return !time.isBefore(ALIPAY_DAYTIME_START) && !time.isAfter(ALIPAY_DAYTIME_END);
    }

    /**
     * 计算宽限期内的下一次 12 小时重试时刻：
     * Stripe 严格 {@code now + retryIntervalHours}；
     * 支付宝对齐 09:00 / 21:00 白天双槽位，同时强制至少间隔 {@code retryIntervalHours - 0.5h}，
     * 杜绝 08:50 或 20:59 失败时被排到几分钟后的下一个槽位破坏 12h 间隔约束。
     */
    public static LocalDateTime computeNextRetryAt(PaymentProviderType provider,
                                                   LocalDateTime now,
                                                   int retryIntervalHours) {
        int hours = Math.max(1, retryIntervalHours);
        if (provider != PaymentProviderType.ALIPAY) {
            return now.plusHours(hours);
        }
        // 最小间隔（默认 11.5h，允许 30 分钟执行抖动对齐 09:00 / 21:00 固定槽位）。
        long minSpacingMinutes = Math.max(60L, hours * 60L - 30L);
        LocalDateTime earliest = now.plusMinutes(minSpacingMinutes);
        LocalDate date = earliest.toLocalDate();
        LocalDateTime morning = date.atTime(ALIPAY_MORNING_SLOT);
        if (!morning.isBefore(earliest)) {
            return morning;
        }
        LocalDateTime evening = date.atTime(ALIPAY_EVENING_SLOT);
        if (!evening.isBefore(earliest)) {
            return evening;
        }
        return date.plusDays(1).atTime(ALIPAY_MORNING_SLOT);
    }

    /**
     * 裁决宽限期是否已耗尽（满最大重试次数或到达 72 小时硬截止，先到者生效）。
     */
    public static boolean isGracePeriodExhausted(int attemptCount,
                                                 int maxAttempts,
                                                 LocalDateTime graceUntil,
                                                 LocalDateTime now) {
        int safeMax = Math.max(1, maxAttempts);
        if (attemptCount >= safeMax) {
            return true;
        }
        return graceUntil != null && !now.isBefore(graceUntil);
    }

    /**
     * 计算当前周期激活后的初始提醒计划（固定北京时间 10:00，优先 T-7；若已过 T-7 则降级 T-3；均过则空）。
     */
    public static NoticeSchedule computeInitialNoticeSchedule(LocalDateTime nextBillingAt, LocalDateTime now) {
        if (nextBillingAt == null || !nextBillingAt.isAfter(now)) {
            return NoticeSchedule.NONE;
        }
        LocalDate billingDate = nextBillingAt.toLocalDate();
        LocalDateTime t7At = billingDate.minusDays(REMIND_BEFORE_DAYS_WEEK).atTime(NOTICE_SEND_TIME);
        if (t7At.isAfter(now)) {
            return new NoticeSchedule(NOTICE_STAGE_T7, t7At);
        }
        LocalDateTime t3At = billingDate.minusDays(REMIND_BEFORE_DAYS_THREE).atTime(NOTICE_SEND_TIME);
        if (t3At.isAfter(now)) {
            return new NoticeSchedule(NOTICE_STAGE_T3, t3At);
        }
        return NoticeSchedule.NONE;
    }

    /**
     * 计算发送完 T-7 站内信后的下一提醒计划（固定为扣款日前 3 天 10:00）。
     */
    public static NoticeSchedule computeNextNoticeAfterT7(LocalDateTime nextBillingAt, LocalDateTime now) {
        if (nextBillingAt == null || !nextBillingAt.isAfter(now)) {
            return NoticeSchedule.NONE;
        }
        LocalDateTime t3At = nextBillingAt.toLocalDate()
                .minusDays(REMIND_BEFORE_DAYS_THREE)
                .atTime(NOTICE_SEND_TIME);
        return new NoticeSchedule(NOTICE_STAGE_T3, t3At);
    }

    /**
     * 判断当前北京时间是否允许发送 T-3 邮件+短信提醒（09:00–21:00，防停机凌晨恢复半夜发短信）。
     */
    public static boolean isWithinT3DaytimeWindow(LocalDateTime now) {
        LocalTime time = now.toLocalTime();
        return !time.isBefore(T3_DAYTIME_START) && !time.isAfter(T3_DAYTIME_END);
    }

    /**
     * 当 T-3 落在夜间时计算顺延后的下一个白天 09:00 窗口。
     */
    public static LocalDateTime deferT3ToDaytime(LocalDateTime now) {
        LocalTime time = now.toLocalTime();
        if (time.isBefore(T3_DAYTIME_START)) {
            return now.toLocalDate().atTime(T3_DAYTIME_START);
        }
        if (time.isAfter(T3_DAYTIME_END)) {
            return now.toLocalDate().plusDays(1).atTime(T3_DAYTIME_START);
        }
        return now;
    }

    /**
     * 校验已付费租户在 {@code RENEW + autoRenew=true} 路径下是否允许开启自动续费（剩余有效期不得超过阈值天数，默认 7 天）。
     */
    public static boolean isWithinAutoRenewEarlyWindow(LocalDateTime currentPlanExpireAt,
                                                       LocalDateTime now,
                                                       int earlyWindowDays) {
        if (currentPlanExpireAt == null) {
            return true;
        }
        int safeDays = Math.max(1, earlyWindowDays);
        return !currentPlanExpireAt.isAfter(now.plusDays(safeDays));
    }

    /** 格式化中文扣款日期（如 {@code 2月1日}）。 */
    public static String formatChineseMonthDay(LocalDateTime dateTime) {
        if (dateTime == null) {
            return "";
        }
        return dateTime.getMonthValue() + "月" + dateTime.getDayOfMonth() + "日";
    }

    /** 下一次提醒计划值对象。 */
    public record NoticeSchedule(String stage, LocalDateTime triggerAt) {
        /** 无需提醒占位。 */
        public static final NoticeSchedule NONE = new NoticeSchedule(null, null);
    }
}
