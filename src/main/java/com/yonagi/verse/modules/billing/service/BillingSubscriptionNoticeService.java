package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.AbstractException;
import com.yonagi.verse.common.messaging.EmailSendService;
import com.yonagi.verse.common.messaging.EmailTemplateRenderer;
import com.yonagi.verse.common.messaging.MessageRequestValidation;
import com.yonagi.verse.common.messaging.MessagingErrorCode;
import com.yonagi.verse.common.messaging.MessagingProperties;
import com.yonagi.verse.common.messaging.SmsSendService;
import com.yonagi.verse.common.messaging.model.EmailSendReqDTO;
import com.yonagi.verse.common.messaging.model.SmsSendReqDTO;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingMoneyConverter;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionSchedulePolicy;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionNoticeDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionNoticeMapper;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.notification.api.NotificationDispatchPort;
import com.yonagi.verse.modules.notification.api.NotificationEvent;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 月付自动续费提醒与扣款失败预警统一编排服务（独立于套餐成本告警通道门槛，标准版与尊享版均可触达）。
 *
 * <p>严格遵守 {@code common/messaging} 规范：
 * <ul>
 *     <li>全部外发均先在独立短事务落库 {@code t_billing_subscription_notice} 并生成紧凑 {@code request_id = "bn-" + id}，
 *     事务提交后再调用 {@link EmailSendService} / {@link SmsSendService}（严禁事务内入队触发 {@code TRANSACTION_ACTIVE}）；</li>
 *     <li>遇 {@link MessagingErrorCode#BUSY} 保留 {@code PENDING} 并维持原 {@code request_id} 指数退避重试；</li>
 *     <li>站内信群发严格先校验收件管理员非空再调用 {@link NotificationDispatchPort#createAndPushIfAbsent}。</li>
 * </ul></p>
 */
@Slf4j
@Service
public class BillingSubscriptionNoticeService {

    public static final String NOTICE_TYPE_REMIND_7D = "REMIND_7D";
    public static final String NOTICE_TYPE_REMIND_3D = "REMIND_3D";
    public static final String NOTICE_TYPE_PAY_FAILED = "PAY_FAILED";
    public static final String NOTICE_TYPE_SUB_UNBOUND = "SUB_UNBOUND";

    public static final String CHANNEL_IN_APP = "IN_APP";
    public static final String CHANNEL_EMAIL = "EMAIL";
    public static final String CHANNEL_SMS = "SMS";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_ACCEPTED = "ACCEPTED";
    public static final String STATUS_SKIPPED = "SKIPPED";
    public static final String STATUS_FAILED = "FAILED";

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter GRACE_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final long[] NOTICE_RETRY_BACKOFF_SECONDS = {30L, 60L, 180L, 300L, 600L};
    private static final int MAX_NOTICE_RETRIES = 5;
    private static final Pattern PHONE_PATTERN = Pattern.compile("^1[3-9][0-9]{9}$");
    private static final Pattern CONTROL_WHITESPACE_PATTERN = Pattern.compile("[\\r\\n\\t]");

    private final BillingSubscriptionNoticeMapper noticeMapper;
    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingSubscriptionTxService subscriptionTxService;
    private final TenantMembershipPort tenantMembership;
    private final UserDirectoryPort userDirectory;
    private final NotificationDispatchPort notificationDispatch;
    private final EmailSendService emailSendService;
    private final SmsSendService smsSendService;
    private final EmailTemplateRenderer emailTemplateRenderer;
    private final AesUtil aesUtil;
    private final MessagingProperties messagingProperties;
    private final BillingProperties billingProperties;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate requiresNewTx;
    private final Clock clock;

    @Autowired
    public BillingSubscriptionNoticeService(BillingSubscriptionNoticeMapper noticeMapper,
                                            BillingSubscriptionMapper subscriptionMapper,
                                            BillingSubscriptionTxService subscriptionTxService,
                                            TenantMembershipPort tenantMembership,
                                            UserDirectoryPort userDirectory,
                                            NotificationDispatchPort notificationDispatch,
                                            EmailSendService emailSendService,
                                            SmsSendService smsSendService,
                                            EmailTemplateRenderer emailTemplateRenderer,
                                            AesUtil aesUtil,
                                            MessagingProperties messagingProperties,
                                            BillingProperties billingProperties,
                                            MeterRegistry meterRegistry,
                                            PlatformTransactionManager transactionManager) {
        this(noticeMapper, subscriptionMapper, subscriptionTxService, tenantMembership, userDirectory,
                notificationDispatch, emailSendService, smsSendService, emailTemplateRenderer, aesUtil,
                messagingProperties, billingProperties, meterRegistry, buildTxTemplate(transactionManager),
                Clock.system(SHANGHAI));
    }

    /** 单测注入自定义 TransactionTemplate 与固定时钟用构造器。 */
    public BillingSubscriptionNoticeService(BillingSubscriptionNoticeMapper noticeMapper,
                                            BillingSubscriptionMapper subscriptionMapper,
                                            BillingSubscriptionTxService subscriptionTxService,
                                            TenantMembershipPort tenantMembership,
                                            UserDirectoryPort userDirectory,
                                            NotificationDispatchPort notificationDispatch,
                                            EmailSendService emailSendService,
                                            SmsSendService smsSendService,
                                            EmailTemplateRenderer emailTemplateRenderer,
                                            AesUtil aesUtil,
                                            MessagingProperties messagingProperties,
                                            BillingProperties billingProperties,
                                            MeterRegistry meterRegistry,
                                            TransactionTemplate requiresNewTx,
                                            Clock clock) {
        this.noticeMapper = noticeMapper;
        this.subscriptionMapper = subscriptionMapper;
        this.subscriptionTxService = subscriptionTxService;
        this.tenantMembership = tenantMembership;
        this.userDirectory = userDirectory;
        this.notificationDispatch = notificationDispatch;
        this.emailSendService = emailSendService;
        this.smsSendService = smsSendService;
        this.emailTemplateRenderer = emailTemplateRenderer;
        this.aesUtil = aesUtil;
        this.messagingProperties = messagingProperties;
        this.billingProperties = billingProperties;
        this.meterRegistry = meterRegistry;
        this.requiresNewTx = requiresNewTx;
        this.clock = clock == null ? Clock.system(SHANGHAI) : clock;
    }

    private static TransactionTemplate buildTxTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        template.setTimeout(5);
        return template;
    }

    /**
     * 处理单条已到达 {@code next_notice_at} 的 {@code ACTIVE} 订阅提醒（T-7 站内信或 T-3 邮件+短信双发）。
     */
    public void processDuePreRenewalNotice(BillingSubscriptionDO sub) {
        if (sub == null) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime nextBillingAt = sub.getNextBillingAt();
        if (nextBillingAt == null || !nextBillingAt.isAfter(now)) {
            subscriptionTxService.advanceNoticeScheduleTx(sub, null, null);
            return;
        }
        String stage = sub.getNextNoticeStage();
        if (BillingSubscriptionSchedulePolicy.NOTICE_STAGE_T7.equals(stage)) {
            BillingSubscriptionSchedulePolicy.NoticeSchedule next =
                    BillingSubscriptionSchedulePolicy.computeNextNoticeAfterT7(nextBillingAt, now);
            int cycleSeq = sub.getCycleSeq() == null ? 1 : sub.getCycleSeq();
            String billingDateText = BillingSubscriptionSchedulePolicy.formatChineseMonthDay(nextBillingAt);
            String amountText = formatAmountWithSymbol(sub.getCurrency(), sub.getRecurringAmountMinor());
            String noticeKey = "R7:" + sub.getSubscriptionNo() + ":c" + cycleSeq;
            // I-08：在同一事务内原子推进 next_notice_at 并预插 PENDING 通知行，崩溃后由 retryPendingNotices 零丢失兜底。
            BillingSubscriptionNoticeDO notice = requiresNewTx.execute(txStatus -> {
                if (subscriptionMapper.casAdvanceNoticeSchedule(
                        sub.getSubscriptionNo(), sub.getVersion(), next.stage(), next.triggerAt()) != 1) {
                    return null;
                }
                return createOrLoadInAppNoticeInCurrentTx(
                        noticeKey, sub, cycleSeq, NOTICE_TYPE_REMIND_7D, billingDateText, amountText);
            });
            if (notice != null && STATUS_PENDING.equals(notice.getStatus())) {
                sendT7InAppEvent(notice, sub);
            }
            return;
        }
        if (BillingSubscriptionSchedulePolicy.NOTICE_STAGE_T3.equals(stage)) {
            if (!BillingSubscriptionSchedulePolicy.isWithinT3DaytimeWindow(now)) {
                LocalDateTime deferred = BillingSubscriptionSchedulePolicy.deferT3ToDaytime(now);
                if (!deferred.isBefore(nextBillingAt)) {
                    subscriptionTxService.advanceNoticeScheduleTx(sub, null, null);
                } else {
                    subscriptionTxService.advanceNoticeScheduleTx(
                            sub, BillingSubscriptionSchedulePolicy.NOTICE_STAGE_T3, deferred);
                }
                return;
            }
            List<Long> adminIds = tenantMembership.listActiveAdminUserIds(sub.getTenantId());
            int cycleSeq = sub.getCycleSeq() == null ? 1 : sub.getCycleSeq();
            String billingDateText = BillingSubscriptionSchedulePolicy.formatChineseMonthDay(nextBillingAt);
            String amountText = formatAmountWithSymbol(sub.getCurrency(), sub.getRecurringAmountMinor());
            // I-08：在同一事务内推进 next_notice_at 并批量预插全部管理员的 EMAIL/SMS PENDING 通知行，彻底消除推进后崩溃丢提醒窗口。
            List<BillingSubscriptionNoticeDO> pendingNotices = requiresNewTx.execute(txStatus -> {
                if (subscriptionMapper.casAdvanceNoticeSchedule(
                        sub.getSubscriptionNo(), sub.getVersion(), null, null) != 1) {
                    return List.of();
                }
                if (adminIds == null || adminIds.isEmpty()) {
                    return List.of();
                }
                List<BillingSubscriptionNoticeDO> created = new ArrayList<>();
                for (Long adminId : adminIds) {
                    if (adminId == null) {
                        continue;
                    }
                    String emailKey = "R3:" + sub.getSubscriptionNo() + ":c" + cycleSeq + ":u" + adminId + ":EMAIL";
                    BillingSubscriptionNoticeDO emailNotice = createOrLoadExternalNoticeInCurrentTx(
                            emailKey, sub, cycleSeq, 0, NOTICE_TYPE_REMIND_3D, CHANNEL_EMAIL,
                            adminId, billingDateText, amountText, null, null);
                    if (emailNotice != null && STATUS_PENDING.equals(emailNotice.getStatus())) {
                        created.add(emailNotice);
                    }
                    String smsKey = "R3:" + sub.getSubscriptionNo() + ":c" + cycleSeq + ":u" + adminId + ":SMS";
                    BillingSubscriptionNoticeDO smsNotice = createOrLoadExternalNoticeInCurrentTx(
                            smsKey, sub, cycleSeq, 0, NOTICE_TYPE_REMIND_3D, CHANNEL_SMS,
                            adminId, billingDateText, amountText, null, null);
                    if (smsNotice != null && STATUS_PENDING.equals(smsNotice.getStatus())) {
                        created.add(smsNotice);
                    }
                }
                return created;
            });
            if (pendingNotices != null) {
                for (BillingSubscriptionNoticeDO pending : pendingNotices) {
                    dispatchExternalNoticeSafely(pending, sub);
                }
            }
            return;
        }
        subscriptionTxService.advanceNoticeScheduleTx(sub, null, null);
    }

    /**
     * 向租户全部有效管理员双发邮件 + 短信扣款失败预警（必须在数据库事务提交后调用；逐管理员逐渠道异常隔离，I-08）。
     */
    public void dispatchPaymentFailedAlerts(BillingSubscriptionDO sub,
                                            int targetCycleSeq,
                                            int attemptNo,
                                            LocalDateTime graceUntil,
                                            String failureReason) {
        if (sub == null) {
            return;
        }
        List<Long> adminIds = tenantMembership.listActiveAdminUserIds(sub.getTenantId());
        if (adminIds == null || adminIds.isEmpty()) {
            log.warn("billing_notice_pay_failed_no_admins subNo={} tenantId={}",
                    sub.getSubscriptionNo(), sub.getTenantId());
            return;
        }
        String amountText = formatAmountWithSymbol(sub.getCurrency(), sub.getRecurringAmountMinor());
        String graceText = graceUntil == null ? "3天后" : graceUntil.format(GRACE_TIME_FORMAT);
        String safeReason = sanitizeParam(failureReason, "支付账户扣款失败", 100);
        String billingDateText = BillingSubscriptionSchedulePolicy.formatChineseMonthDay(
                sub.getNextBillingAt() != null ? sub.getNextBillingAt() : LocalDateTime.now(clock));

        for (Long adminId : adminIds) {
            if (adminId == null) {
                continue;
            }
            try {
                String emailKey = "PF:" + sub.getSubscriptionNo() + ":c" + targetCycleSeq
                        + ":a" + attemptNo + ":u" + adminId + ":EMAIL";
                BillingSubscriptionNoticeDO emailNotice = createOrLoadExternalNoticeTx(
                        emailKey, sub, targetCycleSeq, attemptNo, NOTICE_TYPE_PAY_FAILED, CHANNEL_EMAIL,
                        adminId, billingDateText, amountText, graceText, safeReason);
                if (emailNotice != null && STATUS_PENDING.equals(emailNotice.getStatus())) {
                    dispatchExternalNoticeSafely(emailNotice, sub);
                }
            } catch (RuntimeException ex) {
                log.warn("billing_notice_pay_failed_email_error subNo={} adminId={}",
                        sub.getSubscriptionNo(), adminId, ex);
            }

            try {
                String smsKey = "PF:" + sub.getSubscriptionNo() + ":c" + targetCycleSeq
                        + ":a" + attemptNo + ":u" + adminId + ":SMS";
                BillingSubscriptionNoticeDO smsNotice = createOrLoadExternalNoticeTx(
                        smsKey, sub, targetCycleSeq, attemptNo, NOTICE_TYPE_PAY_FAILED, CHANNEL_SMS,
                        adminId, billingDateText, amountText, graceText, safeReason);
                if (smsNotice != null && STATUS_PENDING.equals(smsNotice.getStatus())) {
                    dispatchExternalNoticeSafely(smsNotice, sub);
                }
            } catch (RuntimeException ex) {
                log.warn("billing_notice_pay_failed_sms_error subNo={} adminId={}",
                        sub.getSubscriptionNo(), adminId, ex);
            }
        }
    }

    /**
     * 签约人退出/被移出/降权/注销或支付方解绑后，通过站内信通知其余有效管理员（事务提交后调用）。
     */
    public void dispatchSubscriptionUnboundNotice(BillingSubscriptionDO sub,
                                                  BillingSubscriptionCancelSource cancelSource,
                                                  Long excludedUserId) {
        if (sub == null || cancelSource == null) {
            return;
        }
        String noticeKey = "UB:" + sub.getSubscriptionNo() + ":" + cancelSource.name();
        BillingSubscriptionNoticeDO notice = createOrLoadInAppNoticeTx(
                noticeKey, sub, sub.getCycleSeq() == null ? 1 : sub.getCycleSeq(),
                NOTICE_TYPE_SUB_UNBOUND, null, null);
        if (notice == null || !STATUS_PENDING.equals(notice.getStatus())) {
            return;
        }
        sendSubscriptionUnboundInAppEvent(notice, sub, cancelSource, excludedUserId);
    }

    /** 定时扫描并重发因 BUSY 或瞬时异常留在 PENDING 的通知记录（严格保持原 request_id / notification_id，逐条隔离异常，B-13）。 */
    public void retryPendingNotices(int batchSize, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        List<BillingSubscriptionNoticeDO> dueNotices = noticeMapper.selectDuePending(now, batchSize);
        if (dueNotices == null || dueNotices.isEmpty()) {
            return;
        }
        for (BillingSubscriptionNoticeDO notice : dueNotices) {
            if (System.nanoTime() >= deadlineNanos) {
                return;
            }
            try {
                BillingSubscriptionDO sub = subscriptionMapper.selectBySubscriptionNo(notice.getSubscriptionNo());
                if (sub == null) {
                    finishNoticeTx(notice.getId(), STATUS_SKIPPED, "SUBSCRIPTION_MISSING");
                    continue;
                }
                if (CHANNEL_IN_APP.equals(notice.getChannel())) {
                    retryInAppNotice(notice, sub);
                } else {
                    dispatchExternalNotice(notice, sub);
                }
            } catch (RuntimeException ex) {
                log.warn("billing_notice_retry_item_failed noticeId={} subNo={} channel={}",
                        notice.getId(), notice.getSubscriptionNo(), notice.getChannel(), ex);
            }
        }
    }

    private void sendT7InAppEvent(BillingSubscriptionNoticeDO notice, BillingSubscriptionDO sub) {
        // I-08：重试发送 T-7 站内信前实时复核订阅仍处于 ACTIVE 且周期未变更，避免已解绑/已续费后仍发送过期提醒。
        if (!BillingSubscriptionStatus.ACTIVE.name().equals(sub.getStatus())
                || !Objects.equals(sub.getCycleSeq(), notice.getCycleSeq())) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "SUBSCRIPTION_NOT_ACTIVE");
            recordNoticeMetric(NOTICE_TYPE_REMIND_7D, CHANNEL_IN_APP, "skipped");
            return;
        }
        List<Long> recipients = tenantMembership.listActiveAdminUserIds(sub.getTenantId());
        if (recipients == null || recipients.isEmpty()) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "NO_ACTIVE_ADMINS");
            return;
        }
        String tenantName = resolveTenantName(sub.getTenantId());
        String planName = resolvePlanName(sub.getPlanTier());
        String providerName = resolveProviderName(sub.getProvider());

        NotificationEvent event = new NotificationEvent();
        event.setNotificationId(notice.getNotificationId());
        event.setTenantId(sub.getTenantId());
        event.setType("SYSTEM");
        event.setSeverity("INFO");
        event.setTitle("套餐自动续费提醒（" + notice.getBillingDateText() + "）");
        event.setContent("您管理的团队租户「" + tenantName + "」已开启「" + planName + "」按月自动续费，系统将于 "
                + notice.getBillingDateText() + " 通过 " + providerName + " 自动扣款 "
                + notice.getAmountText() + "。如需取消自动续费，可随时在套餐管理页面或支付端解绑。");
        event.setRecipientUserIds(recipients);
        try {
            notificationDispatch.createAndPushIfAbsent(event);
            finishNoticeTx(notice.getId(), STATUS_ACCEPTED, null);
            recordNoticeMetric(NOTICE_TYPE_REMIND_7D, CHANNEL_IN_APP, "accepted");
        } catch (RuntimeException ex) {
            handleRetryableFailure(notice, ex.getClass().getSimpleName());
        }
    }

    private void sendSubscriptionUnboundInAppEvent(BillingSubscriptionNoticeDO notice,
                                                   BillingSubscriptionDO sub,
                                                   BillingSubscriptionCancelSource cancelSource,
                                                   Long excludedUserId) {
        List<Long> activeAdmins = tenantMembership.listActiveAdminUserIds(sub.getTenantId());
        List<Long> recipients = new ArrayList<>();
        if (activeAdmins != null) {
            for (Long uid : activeAdmins) {
                if (uid != null && !Objects.equals(uid, excludedUserId)) {
                    recipients.add(uid);
                }
            }
        }
        if (recipients.isEmpty()) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "NO_REMAINING_ADMINS");
            return;
        }

        String tenantName = resolveTenantName(sub.getTenantId());
        String planName = resolvePlanName(sub.getPlanTier());
        String reasonLabel = describeCancelSource(cancelSource);
        String expireHint = sub.getCurrentPeriodEnd() == null
                ? "当前套餐有效期不受影响"
                : "当前付费权益可使用至 " + sub.getCurrentPeriodEnd().format(GRACE_TIME_FORMAT);

        NotificationEvent event = new NotificationEvent();
        event.setNotificationId(notice.getNotificationId());
        event.setTenantId(sub.getTenantId());
        event.setType("SYSTEM");
        event.setSeverity("WARNING");
        event.setTitle("团队租户自动续费已自动解绑");
        event.setContent("团队租户「" + tenantName + "」的「" + planName + "」按月自动续费已" + reasonLabel
                + "。" + expireHint + "，如需继续自动续费请由其他管理员重新开启。");
        event.setRecipientUserIds(recipients);
        try {
            notificationDispatch.createAndPushIfAbsent(event);
            finishNoticeTx(notice.getId(), STATUS_ACCEPTED, null);
            recordNoticeMetric(NOTICE_TYPE_SUB_UNBOUND, CHANNEL_IN_APP, "accepted");
        } catch (RuntimeException ex) {
            handleRetryableFailure(notice, ex.getClass().getSimpleName());
        }
    }

    private void retryInAppNotice(BillingSubscriptionNoticeDO notice, BillingSubscriptionDO sub) {
        if (NOTICE_TYPE_REMIND_7D.equals(notice.getNoticeType())) {
            sendT7InAppEvent(notice, sub);
            return;
        }
        if (NOTICE_TYPE_SUB_UNBOUND.equals(notice.getNoticeType())) {
            BillingSubscriptionCancelSource source = BillingSubscriptionCancelSource.fromCode(sub.getCancelSource());
            if (source == null) {
                finishNoticeTx(notice.getId(), STATUS_SKIPPED, "UNKNOWN_CANCEL_SOURCE");
                return;
            }
            // I-08：统一渲染文案并仅在非 PROVIDER_USER 解绑时排除原签约人（支付方自助解绑应通知全部管理员含本人）。
            Long excluded = source == BillingSubscriptionCancelSource.PROVIDER_USER ? null : sub.getSubscriberUserId();
            sendSubscriptionUnboundInAppEvent(notice, sub, source, excluded);
        }
    }

    private void dispatchExternalNoticeSafely(BillingSubscriptionNoticeDO notice, BillingSubscriptionDO sub) {
        try {
            dispatchExternalNotice(notice, sub);
        } catch (RuntimeException ex) {
            log.warn("billing_notice_external_dispatch_failed noticeId={} subNo={} channel={}",
                    notice.getId(), sub.getSubscriptionNo(), notice.getChannel(), ex);
        }
    }

    private void dispatchExternalNotice(BillingSubscriptionNoticeDO notice, BillingSubscriptionDO sub) {
        if (notice.getRequestId() == null || notice.getRequestId().isBlank()) {
            finishNoticeTx(notice.getId(), STATUS_FAILED, "MISSING_REQUEST_ID");
            return;
        }
        UserDirectoryPort.UserContactView contact = userDirectory.findActiveUserContact(notice.getRecipientUserId())
                .orElse(null);
        if (contact == null) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "USER_INACTIVE");
            recordNoticeMetric(notice.getNoticeType(), notice.getChannel(), "skipped");
            return;
        }
        if (CHANNEL_EMAIL.equals(notice.getChannel())) {
            dispatchEmailNotice(notice, sub, contact);
        } else if (CHANNEL_SMS.equals(notice.getChannel())) {
            dispatchSmsNotice(notice, sub, contact);
        }
    }

    private void dispatchEmailNotice(BillingSubscriptionNoticeDO notice,
                                     BillingSubscriptionDO sub,
                                     UserDirectoryPort.UserContactView contact) {
        if ("disabled".equalsIgnoreCase(messagingProperties.getEmail().getProvider())) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "EMAIL_DISABLED");
            recordNoticeMetric(notice.getNoticeType(), CHANNEL_EMAIL, "skipped");
            return;
        }
        if (contact.email() == null || contact.email().isBlank()) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "EMAIL_NOT_BOUND");
            recordNoticeMetric(notice.getNoticeType(), CHANNEL_EMAIL, "skipped");
            return;
        }
        String plainEmail = safeDecrypt(contact.email());
        if (plainEmail == null || !MessageRequestValidation.email(plainEmail)) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "EMAIL_INVALID");
            recordNoticeMetric(notice.getNoticeType(), CHANNEL_EMAIL, "skipped");
            return;
        }

        String tenantName = sanitizeParam(resolveTenantName(sub.getTenantId()), "团队租户", 64);
        String planName = sanitizeParam(resolvePlanName(sub.getPlanTier()), "付费版", 32);
        String manageUrl = resolveManageUrl();

        String scene;
        Map<String, String> params = new LinkedHashMap<>();
        if (NOTICE_TYPE_REMIND_3D.equals(notice.getNoticeType())) {
            scene = BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER;
            params.put("tenantName", tenantName);
            params.put("billingDate", sanitizeParam(notice.getBillingDateText(), "即将", 16));
            params.put("planName", planName);
            params.put("providerName", sanitizeParam(resolveProviderName(sub.getProvider()), "绑定渠道", 32));
            params.put("amount", sanitizeParam(notice.getAmountText(), "套餐月付费用", 32));
            params.put("manageUrl", manageUrl);
        } else {
            scene = BillingSubscriptionNoticeEligibility.SCENE_RENEW_PAY_FAILED;
            params.put("tenantName", tenantName);
            params.put("planName", planName);
            params.put("failureReason", sanitizeParam(notice.getFailureReasonText(), "支付账户扣款失败", 100));
            params.put("graceUntil", sanitizeParam(notice.getGraceUntilText(), "3天后", 32));
            params.put("manageUrl", manageUrl);
        }

        try {
            EmailTemplateRenderer.RenderedEmail rendered = emailTemplateRenderer.render(scene, params);
            emailSendService.send(new EmailSendReqDTO(
                    notice.getRequestId(), scene, notice.getRecipientUserId(), notice.getTenantId(),
                    plainEmail, rendered.subject(), rendered.content(), null));
            finishNoticeTx(notice.getId(), STATUS_ACCEPTED, null);
            recordNoticeMetric(notice.getNoticeType(), CHANNEL_EMAIL, "accepted");
        } catch (AbstractException ex) {
            handleMessagingException(notice, ex);
        } catch (RuntimeException ex) {
            handleRetryableFailure(notice, ex.getClass().getSimpleName());
        }
    }

    private void dispatchSmsNotice(BillingSubscriptionNoticeDO notice,
                                   BillingSubscriptionDO sub,
                                   UserDirectoryPort.UserContactView contact) {
        if ("disabled".equalsIgnoreCase(messagingProperties.getSms().getProvider())) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "SMS_DISABLED");
            recordNoticeMetric(notice.getNoticeType(), CHANNEL_SMS, "skipped");
            return;
        }
        if (contact.phone() == null || contact.phone().isBlank()) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "PHONE_NOT_BOUND");
            recordNoticeMetric(notice.getNoticeType(), CHANNEL_SMS, "skipped");
            return;
        }
        String plainPhone = safeDecrypt(contact.phone());
        if (plainPhone == null || !PHONE_PATTERN.matcher(plainPhone).matches()) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "PHONE_INVALID");
            recordNoticeMetric(notice.getNoticeType(), CHANNEL_SMS, "skipped");
            return;
        }

        boolean isReminder = NOTICE_TYPE_REMIND_3D.equals(notice.getNoticeType());
        String scene = isReminder
                ? BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER
                : BillingSubscriptionNoticeEligibility.SCENE_RENEW_PAY_FAILED;
        String templateCode = isReminder
                ? messagingProperties.getSms().getBillingRenewReminderTemplateCode()
                : messagingProperties.getSms().getBillingRenewPayFailedTemplateCode();
        if (templateCode == null || templateCode.isBlank()) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, "SMS_TEMPLATE_MISSING");
            recordNoticeMetric(notice.getNoticeType(), CHANNEL_SMS, "skipped");
            return;
        }

        String tenantName = sanitizeParam(resolveTenantName(sub.getTenantId()), "团队租户", 32);
        String planName = sanitizeParam(resolvePlanName(sub.getPlanTier()), "付费版", 20);
        Map<String, String> params = new LinkedHashMap<>();
        params.put("tenantName", tenantName);
        params.put("planName", planName);
        if (isReminder) {
            params.put("billingDate", sanitizeParam(notice.getBillingDateText(), "即将", 16));
            params.put("amount", sanitizeParam(notice.getAmountText(), "套餐月付费用", 32));
        } else {
            params.put("failureReason", sanitizeParam(notice.getFailureReasonText(), "扣款失败", 64));
            params.put("graceUntil", sanitizeParam(notice.getGraceUntilText(), "3天后", 32));
        }

        try {
            smsSendService.send(new SmsSendReqDTO(
                    notice.getRequestId(), scene, notice.getRecipientUserId(), notice.getTenantId(),
                    messagingProperties.getSms().getSignName(), plainPhone, templateCode.trim(), params));
            finishNoticeTx(notice.getId(), STATUS_ACCEPTED, null);
            recordNoticeMetric(notice.getNoticeType(), CHANNEL_SMS, "accepted");
        } catch (AbstractException ex) {
            handleMessagingException(notice, ex);
        } catch (RuntimeException ex) {
            handleRetryableFailure(notice, ex.getClass().getSimpleName());
        }
    }

    private void handleMessagingException(BillingSubscriptionNoticeDO notice, AbstractException ex) {
        String errorCode = ex.getErrorCode();
        if (MessagingErrorCode.BUSY.code().equals(errorCode)
                || MessagingErrorCode.RECORD_FAILED.code().equals(errorCode)
                || MessagingErrorCode.UNKNOWN.code().equals(errorCode)) {
            handleRetryableFailure(notice, errorCode);
            return;
        }
        if (MessagingErrorCode.DISABLED.code().equals(errorCode)) {
            finishNoticeTx(notice.getId(), STATUS_SKIPPED, errorCode);
            recordNoticeMetric(notice.getNoticeType(), notice.getChannel(), "skipped");
            return;
        }
        finishNoticeTx(notice.getId(), STATUS_FAILED, errorCode);
        recordNoticeMetric(notice.getNoticeType(), notice.getChannel(), "failed");
        log.warn("billing_notice_rejected noticeId={} noticeType={} channel={} errorCode={}",
                notice.getId(), notice.getNoticeType(), notice.getChannel(), errorCode);
    }

    private void handleRetryableFailure(BillingSubscriptionNoticeDO notice, String reasonCode) {
        int currentRetry = notice.getRetryCount() == null ? 0 : notice.getRetryCount();
        if (currentRetry + 1 >= MAX_NOTICE_RETRIES) {
            finishNoticeTx(notice.getId(), STATUS_FAILED, truncate(reasonCode, 64));
            recordNoticeMetric(notice.getNoticeType(), notice.getChannel(), "failed_exhausted");
            log.warn("billing_notice_retry_exhausted noticeId={} noticeType={} channel={} reason={}",
                    notice.getId(), notice.getNoticeType(), notice.getChannel(), reasonCode);
            return;
        }
        int idx = Math.min(currentRetry, NOTICE_RETRY_BACKOFF_SECONDS.length - 1);
        LocalDateTime nextRetryAt = LocalDateTime.now(clock).plusSeconds(NOTICE_RETRY_BACKOFF_SECONDS[idx]);
        requiresNewTx.executeWithoutResult(status ->
                noticeMapper.scheduleRetry(notice.getId(), truncate(reasonCode, 64), nextRetryAt));
        recordNoticeMetric(notice.getNoticeType(), notice.getChannel(), "retry_scheduled");
    }

    private BillingSubscriptionNoticeDO createOrLoadInAppNoticeTx(String noticeKey,
                                                                  BillingSubscriptionDO sub,
                                                                  int cycleSeq,
                                                                  String noticeType,
                                                                  String billingDateText,
                                                                  String amountText) {
        return requiresNewTx.execute(status -> createOrLoadInAppNoticeInCurrentTx(
                noticeKey, sub, cycleSeq, noticeType, billingDateText, amountText));
    }

    private BillingSubscriptionNoticeDO createOrLoadInAppNoticeInCurrentTx(String noticeKey,
                                                                           BillingSubscriptionDO sub,
                                                                           int cycleSeq,
                                                                           String noticeType,
                                                                           String billingDateText,
                                                                           String amountText) {
        BillingSubscriptionNoticeDO existing = noticeMapper.selectByNoticeKey(noticeKey);
        if (existing != null) {
            return existing;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        BillingSubscriptionNoticeDO row = new BillingSubscriptionNoticeDO();
        row.setNoticeKey(noticeKey);
        row.setSubscriptionNo(sub.getSubscriptionNo());
        row.setTenantId(sub.getTenantId());
        row.setCycleSeq(cycleSeq);
        row.setAttemptNo(0);
        row.setNoticeType(noticeType);
        row.setChannel(CHANNEL_IN_APP);
        row.setRecipientUserId(0L);
        row.setNotificationId(SnowflakeIdUtil.nextId());
        row.setBillingDateText(billingDateText);
        row.setAmountText(amountText);
        row.setStatus(STATUS_PENDING);
        row.setRetryCount(0);
        row.setNextRetryAt(now.plusMinutes(1));
        row.setCreateTime(now);
        row.setUpdateTime(now);
        try {
            noticeMapper.insert(row);
            return row;
        } catch (DuplicateKeyException ex) {
            return noticeMapper.selectByNoticeKey(noticeKey);
        }
    }

    private BillingSubscriptionNoticeDO createOrLoadExternalNoticeTx(String noticeKey,
                                                                     BillingSubscriptionDO sub,
                                                                     int cycleSeq,
                                                                     int attemptNo,
                                                                     String noticeType,
                                                                     String channel,
                                                                     Long recipientUserId,
                                                                     String billingDateText,
                                                                     String amountText,
                                                                     String graceUntilText,
                                                                     String failureReasonText) {
        return requiresNewTx.execute(status -> createOrLoadExternalNoticeInCurrentTx(
                noticeKey, sub, cycleSeq, attemptNo, noticeType, channel, recipientUserId,
                billingDateText, amountText, graceUntilText, failureReasonText));
    }

    private BillingSubscriptionNoticeDO createOrLoadExternalNoticeInCurrentTx(String noticeKey,
                                                                              BillingSubscriptionDO sub,
                                                                              int cycleSeq,
                                                                              int attemptNo,
                                                                              String noticeType,
                                                                              String channel,
                                                                              Long recipientUserId,
                                                                              String billingDateText,
                                                                              String amountText,
                                                                              String graceUntilText,
                                                                              String failureReasonText) {
        BillingSubscriptionNoticeDO existing = noticeMapper.selectByNoticeKey(noticeKey);
        if (existing != null) {
            if (existing.getRequestId() == null && existing.getId() != null) {
                String compactRequestId = "bn-" + existing.getId();
                noticeMapper.updateRequestId(existing.getId(), compactRequestId);
                existing.setRequestId(compactRequestId);
            }
            return existing;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        BillingSubscriptionNoticeDO row = new BillingSubscriptionNoticeDO();
        row.setNoticeKey(noticeKey);
        row.setSubscriptionNo(sub.getSubscriptionNo());
        row.setTenantId(sub.getTenantId());
        row.setCycleSeq(cycleSeq);
        row.setAttemptNo(attemptNo);
        row.setNoticeType(noticeType);
        row.setChannel(channel);
        row.setRecipientUserId(recipientUserId);
        row.setBillingDateText(billingDateText);
        row.setAmountText(amountText);
        row.setGraceUntilText(graceUntilText);
        row.setFailureReasonText(truncate(failureReasonText, 128));
        row.setStatus(STATUS_PENDING);
        row.setRetryCount(0);
        row.setNextRetryAt(now.plusMinutes(1));
        row.setCreateTime(now);
        row.setUpdateTime(now);
        try {
            noticeMapper.insert(row);
            String compactRequestId = "bn-" + row.getId();
            noticeMapper.updateRequestId(row.getId(), compactRequestId);
            row.setRequestId(compactRequestId);
            return row;
        } catch (DuplicateKeyException ex) {
            BillingSubscriptionNoticeDO concurrent = noticeMapper.selectByNoticeKey(noticeKey);
            if (concurrent != null && concurrent.getRequestId() == null && concurrent.getId() != null) {
                String compactRequestId = "bn-" + concurrent.getId();
                noticeMapper.updateRequestId(concurrent.getId(), compactRequestId);
                concurrent.setRequestId(compactRequestId);
            }
            return concurrent;
        }
    }

    private void finishNoticeTx(Long id, String status, String reasonCode) {
        if (id == null) {
            return;
        }
        requiresNewTx.executeWithoutResult(txStatus ->
                noticeMapper.markFinished(id, status, truncate(reasonCode, 64)));
    }

    private String resolveManageUrl() {
        String base = billingProperties.getReturnBaseUrl();
        if (base == null || base.isBlank()) {
            return "请登录 Verse 控制台查看";
        }
        String normalized = BillingProperties.normalizeHttpBaseUrl(base, "verse.billing.return-base-url");
        return normalized + "/tenants";
    }

    private String resolveTenantName(Long tenantId) {
        return tenantMembership.findTenant(tenantId, false)
                .map(TenantAccessPort.TenantSnapshot::name)
                .filter(name -> name != null && !name.isBlank())
                .orElse("团队租户");
    }

    private static String resolvePlanName(String planTier) {
        TenantPlanTier tier = TenantPlanTier.fromCode(planTier);
        return tier == null ? "付费版" : tier.displayName();
    }

    private static String resolveProviderName(String provider) {
        PaymentProviderType type = PaymentProviderType.fromCode(provider);
        return type == null ? "绑定支付渠道" : type.displayName();
    }

    private static String formatAmountWithSymbol(String currencyCode, Long amountMinor) {
        BillingCurrency currency = BillingCurrency.fromCode(currencyCode);
        String symbol = currency == null ? "¥" : currency.symbol();
        String major = amountMinor == null || amountMinor <= 0L
                ? "0.00" : BillingMoneyConverter.minorToMajorString(amountMinor);
        return symbol + major;
    }

    private static String describeCancelSource(BillingSubscriptionCancelSource source) {
        return switch (source) {
            case SUBSCRIBER_LEFT -> "因原签约管理员退出租户而自动解绑";
            case SUBSCRIBER_REMOVED -> "因原签约管理员被移出租户而自动解绑";
            case SUBSCRIBER_DEMOTED -> "因原签约管理员被调整为普通成员而自动解绑";
            case SUBSCRIBER_ACCOUNT_CLOSED -> "因原签约管理员注销账号而自动解绑";
            case PROVIDER_USER -> "在支付渠道侧完成解绑";
            default -> "自动解绑关闭";
        };
    }

    private String safeDecrypt(String encrypted) {
        try {
            return aesUtil.decrypt(encrypted);
        } catch (RuntimeException ex) {
            log.warn("billing_notice_decrypt_failed type={}", ex.getClass().getSimpleName());
            return null;
        }
    }

    static String sanitizeParam(String raw, String fallback, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = CONTROL_WHITESPACE_PATTERN.matcher(raw).replaceAll(" ");
        // I-09：循环剔除嵌套的 "${"（如 "$${{"），杜绝下游邮件模板渲染器占位符注入报错。
        while (cleaned.contains("${")) {
            cleaned = cleaned.replace("${", "");
        }
        cleaned = cleaned.trim();
        if (cleaned.isEmpty()) {
            return fallback;
        }
        return cleaned.length() <= maxLen ? cleaned : cleaned.substring(0, maxLen);
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private void recordNoticeMetric(String noticeType, String channel, String outcome) {
        meterRegistry.counter("verse.billing.subscription.notice.total",
                "type", noticeType,
                "channel", channel,
                "outcome", outcome).increment();
    }
}
