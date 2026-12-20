package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.messaging.EmailSendService;
import com.yonagi.verse.common.messaging.EmailTemplateRenderer;
import com.yonagi.verse.common.messaging.MessageChannel;
import com.yonagi.verse.common.messaging.MessageSubmissionStatus;
import com.yonagi.verse.common.messaging.MessagingErrorCode;
import com.yonagi.verse.common.messaging.MessagingProperties;
import com.yonagi.verse.common.messaging.SendAttemptContext;
import com.yonagi.verse.common.messaging.SendRecordStore;
import com.yonagi.verse.common.messaging.SmsSendService;
import com.yonagi.verse.common.messaging.model.EmailSendReqDTO;
import com.yonagi.verse.common.messaging.model.MessageSubmissionRespDTO;
import com.yonagi.verse.common.messaging.model.SmsSendReqDTO;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BillingSubscriptionNoticeAndEligibilityTest {

    @Test
    void t7AdvancesToT3AndT3DualSendsEmailSmsWithBusyRetryAndNightDeferral() {
        BillingSubscriptionNoticeMapper noticeMapper = mock(BillingSubscriptionNoticeMapper.class);
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingSubscriptionTxService subTxService = mock(BillingSubscriptionTxService.class);
        TenantMembershipPort membership = mock(TenantMembershipPort.class);
        UserDirectoryPort userDirectory = mock(UserDirectoryPort.class);
        NotificationDispatchPort notificationDispatch = mock(NotificationDispatchPort.class);
        EmailSendService emailSend = mock(EmailSendService.class);
        SmsSendService smsSend = mock(SmsSendService.class);
        EmailTemplateRenderer renderer = new EmailTemplateRenderer(
                new ClassPathResource("messaging/email/templates.yml"));
        AesUtil aesUtil = mock(AesUtil.class);
        MessagingProperties msgProps = new MessagingProperties();
        msgProps.getEmail().setProvider("mailpit");
        msgProps.getSms().setProvider("sms-dev");
        msgProps.getSms().setSignName("Verse");
        msgProps.getSms().setBillingRenewReminderTemplateCode("10009");
        msgProps.getSms().setBillingRenewPayFailedTemplateCode("10010");
        BillingProperties billingProps = new BillingProperties();
        billingProps.setReturnBaseUrl("https://app.example.com");

        TransactionTemplate immediateTx = immediateTransactionTemplate();
        AtomicLong seq = new AtomicLong(100L);
        doAnswer(inv -> {
            BillingSubscriptionNoticeDO row = inv.getArgument(0);
            row.setId(seq.incrementAndGet());
            return 1;
        }).when(noticeMapper).insert(any(BillingSubscriptionNoticeDO.class));

        // 10:00 Asia/Shanghai
        Clock daytimeClock = Clock.fixed(Instant.parse("2026-02-22T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
        BillingSubscriptionNoticeService service = new BillingSubscriptionNoticeService(
                noticeMapper, subMapper, subTxService, membership, userDirectory, notificationDispatch,
                emailSend, smsSend, renderer, aesUtil, msgProps, billingProps,
                new SimpleMeterRegistry(), immediateTx, daytimeClock);

        BillingSubscriptionDO sub = new BillingSubscriptionDO();
        sub.setSubscriptionNo("SUB_N1");
        sub.setTenantId(100L);
        sub.setPlanTier("STANDARD");
        sub.setProvider("ALIPAY");
        sub.setCurrency("CNY");
        sub.setRecurringAmountMinor(29900L);
        sub.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        sub.setCycleSeq(1);
        sub.setNextBillingAt(LocalDateTime.of(2026, 3, 1, 9, 0));
        sub.setNextNoticeStage("T7");
        sub.setVersion(1L);

        when(subMapper.casAdvanceNoticeSchedule(eq("SUB_N1"), eq(1L), eq("T3"),
                eq(LocalDateTime.of(2026, 2, 26, 10, 0)))).thenReturn(1);
        when(membership.listActiveAdminUserIds(100L)).thenReturn(List.of(10L));
        when(membership.findTenant(100L, false)).thenReturn(Optional.of(
                new TenantAccessPort.TenantSnapshot(100L, "AlphaTeam", "TEAM", TenantPlanTier.STANDARD,
                        1L, 10L, 1, 60, 60000, 1, 1, 1)));

        // 1. T-7 原子预插 PENDING 通知并推进到 T-3，事务外发送站内信（I-08）
        service.processDuePreRenewalNotice(sub);
        ArgumentCaptor<NotificationEvent> notifCaptor = ArgumentCaptor.forClass(NotificationEvent.class);
        verify(notificationDispatch).createAndPushIfAbsent(notifCaptor.capture());
        assertTrue(notifCaptor.getValue().getContent().contains("3月1日"));
        assertTrue(notifCaptor.getValue().getContent().contains("¥299.00"));

        // 2. T-3 在夜间 02:00 不发短信而是顺延到 09:00
        Clock nightClock = Clock.fixed(Instant.parse("2026-02-25T18:00:00Z"), ZoneId.of("Asia/Shanghai")); // 02:00 CST
        BillingSubscriptionNoticeService nightService = new BillingSubscriptionNoticeService(
                noticeMapper, subMapper, subTxService, membership, userDirectory, notificationDispatch,
                emailSend, smsSend, renderer, aesUtil, msgProps, billingProps,
                new SimpleMeterRegistry(), immediateTx, nightClock);
        sub.setNextNoticeStage("T3");
        nightService.processDuePreRenewalNotice(sub);
        verify(subTxService).advanceNoticeScheduleTx(eq(sub), eq("T3"), eq(LocalDateTime.of(2026, 2, 26, 9, 0)));
        verify(smsSend, never()).send(any());

        // 3. T-3 白天双发 Email + SMS（模拟 SMS 遇 BUSY 退避保留 PENDING 且 request_id = bn-{id}）
        when(subMapper.casAdvanceNoticeSchedule(eq("SUB_N1"), eq(1L), eq(null), eq(null))).thenReturn(1);
        when(userDirectory.findActiveUserContact(10L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserContactView(10L, "alice", "Alice",
                        "enc_phone", "hash_p", "enc_email", "hash_e", 1, 0, 100L)));
        when(aesUtil.decrypt("enc_email")).thenReturn("admin@example.com");
        when(aesUtil.decrypt("enc_phone")).thenReturn("13800138000");
        when(smsSend.send(any(SmsSendReqDTO.class))).thenThrow(new ServerException(MessagingErrorCode.BUSY));

        service.processDuePreRenewalNotice(sub);

        ArgumentCaptor<EmailSendReqDTO> emailCaptor = ArgumentCaptor.forClass(EmailSendReqDTO.class);
        verify(emailSend).send(emailCaptor.capture());
        assertTrue(emailCaptor.getValue().requestId().startsWith("bn-"));
        assertEquals(BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, emailCaptor.getValue().scene());
        verify(noticeMapper).scheduleRetry(anyLong(), eq(MessagingErrorCode.BUSY.code()), any());

        // 4. I-09：扣款失败原因含嵌套 $${{...}} 模板占位符必须循环剥离，杜绝二次拼接注入
        service.dispatchPaymentFailedAlerts(sub, 2, 1, LocalDateTime.of(2026, 3, 4, 9, 0), "$${{code}}失败");
        ArgumentCaptor<EmailSendReqDTO> failEmailCap = ArgumentCaptor.forClass(EmailSendReqDTO.class);
        verify(emailSend, org.mockito.Mockito.atLeast(2)).send(failEmailCap.capture());
        EmailSendReqDTO failMail = failEmailCap.getAllValues().get(failEmailCap.getAllValues().size() - 1);
        assertTrue(!failMail.textBody().contains("${"));
    }

    @Test
    void eligibilityAllowsPayFailedOnExpiredAndBlocksRecoveredOrUnauthorizedRecipients() {
        BillingSubscriptionNoticeMapper noticeMapper = mock(BillingSubscriptionNoticeMapper.class);
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        TenantMembershipPort membership = mock(TenantMembershipPort.class);
        UserDirectoryPort userDirectory = mock(UserDirectoryPort.class);
        SendRecordStore recordStore = mock(SendRecordStore.class);

        BillingSubscriptionNoticeEligibility eligibility = new BillingSubscriptionNoticeEligibility(
                noticeMapper, subMapper, membership, userDirectory, recordStore);

        BillingSubscriptionNoticeDO payFailNotice = new BillingSubscriptionNoticeDO();
        payFailNotice.setId(55L);
        payFailNotice.setRequestId("bn-55");
        payFailNotice.setSubscriptionNo("SUB_1");
        payFailNotice.setTenantId(100L);
        payFailNotice.setCycleSeq(2);
        payFailNotice.setNoticeType(BillingSubscriptionNoticeService.NOTICE_TYPE_PAY_FAILED);
        payFailNotice.setChannel("SMS");
        payFailNotice.setRecipientUserId(10L);
        when(noticeMapper.selectByRequestId("bn-55")).thenReturn(payFailNotice);

        when(membership.findTenant(100L, true)).thenReturn(Optional.of(
                new TenantAccessPort.TenantSnapshot(100L, "TeamA", "TEAM", TenantPlanTier.STANDARD,
                        1L, 10L, 1, 60, 60000, 1, 1, 1)));
        when(membership.recipientRole(100L, 10L)).thenReturn("ADMIN");
        when(userDirectory.findActiveUserContact(10L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserContactView(10L, "alice", "Alice",
                        "enc_p", "phone_hash_ok", "enc_e", "email_hash_ok", 1, 0, 100L)));
        when(recordStore.lockAttempt(anyString(), eq("bn-55"), eq(10L), eq(100L), any())).thenReturn(true);

        SendAttemptContext attempt = new SendAttemptContext(
                MessageChannel.SMS, 999L, "tok-1", 1, "phone_hash_ok");

        // 1. 第 6 次失败已转 EXPIRED（PAYMENT_RETRY_EXHAUSTED）：PAY_FAILED 必须放行！
        BillingSubscriptionDO expiredSub = new BillingSubscriptionDO();
        expiredSub.setSubscriptionNo("SUB_1");
        expiredSub.setStatus(BillingSubscriptionStatus.EXPIRED.name());
        expiredSub.setCancelSource("PAYMENT_RETRY_EXHAUSTED");
        expiredSub.setCycleSeq(1);
        when(subMapper.selectBySubscriptionNo("SUB_1")).thenReturn(expiredSub);
        assertNull(eligibility.verify(BillingSubscriptionNoticeEligibility.SCENE_RENEW_PAY_FAILED, "bn-55", attempt));

        // 1.5 I-09：因到期降级终止的 EXPIRED（非 PAYMENT_RETRY_EXHAUSTED）必须取消 PAY_FAILED 补发
        expiredSub.setCancelSource("PLAN_EXPIRED_DOWNGRADED");
        MessageSubmissionRespDTO nonRetryExpired = eligibility.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_PAY_FAILED, "bn-55", attempt);
        assertNotNull(nonRetryExpired);
        assertEquals(MessageSubmissionStatus.CANCELLED, nonRetryExpired.status());
        assertEquals("SUBSCRIPTION_RECOVERED_OR_CHANGED", nonRetryExpired.errorCode());
        expiredSub.setCancelSource("PAYMENT_RETRY_EXHAUSTED");

        // 2. 若已扣款恢复为 ACTIVE：必须取消外发
        expiredSub.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        MessageSubmissionRespDTO cancelled = eligibility.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_PAY_FAILED, "bn-55", attempt);
        assertNotNull(cancelled);
        assertEquals(MessageSubmissionStatus.CANCELLED, cancelled.status());
        assertEquals("SUBSCRIPTION_RECOVERED_OR_CHANGED", cancelled.errorCode());

        // 3. 联系方式哈希变更 -> CANCELLED
        SendAttemptContext staleContact = new SendAttemptContext(
                MessageChannel.SMS, 999L, "tok-1", 1, "old_hash");
        MessageSubmissionRespDTO contactChanged = eligibility.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_PAY_FAILED, "bn-55", staleContact);
        assertEquals("CONTACT_CHANGED", contactChanged.errorCode());
    }

    private static TransactionTemplate immediateTransactionTemplate() {
        return new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(mock(TransactionStatus.class));
            }

            @Override
            public void executeWithoutResult(Consumer<TransactionStatus> action) {
                action.accept(mock(TransactionStatus.class));
            }
        };
    }
}
