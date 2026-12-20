package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.messaging.EmailSendService;
import com.yonagi.verse.common.messaging.EmailTemplateRenderer;
import com.yonagi.verse.common.messaging.MessageChannel;
import com.yonagi.verse.common.messaging.MessagingErrorCode;
import com.yonagi.verse.common.messaging.MessagingProperties;
import com.yonagi.verse.common.messaging.SendAttemptContext;
import com.yonagi.verse.common.messaging.SendRecordStore;
import com.yonagi.verse.common.messaging.SmsSendService;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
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
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 补齐 {@link BillingSubscriptionNoticeService} 与 {@link BillingSubscriptionNoticeEligibility} 全分支覆盖率。
 */
class BillingSubscriptionNoticeExpandedTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Clock DAY_CLOCK = Clock.fixed(Instant.parse("2026-02-22T02:00:00Z"), SHANGHAI);

    @Test
    void noticeServiceCoversUnboundRetryPendingChannelsErrorClassificationAndHelpers() {
        BillingSubscriptionNoticeMapper noticeMapper = mock(BillingSubscriptionNoticeMapper.class);
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingSubscriptionTxService subTx = mock(BillingSubscriptionTxService.class);
        TenantMembershipPort membership = mock(TenantMembershipPort.class);
        UserDirectoryPort userDir = mock(UserDirectoryPort.class);
        NotificationDispatchPort notifDispatch = mock(NotificationDispatchPort.class);
        EmailSendService emailSend = mock(EmailSendService.class);
        SmsSendService smsSend = mock(SmsSendService.class);
        EmailTemplateRenderer renderer = new EmailTemplateRenderer(
                new ClassPathResource("messaging/email/templates.yml"));
        AesUtil aes = mock(AesUtil.class);
        MessagingProperties msgProps = new MessagingProperties();
        msgProps.getEmail().setProvider("mailpit");
        msgProps.getSms().setProvider("sms-dev");
        msgProps.getSms().setSignName("Verse");
        msgProps.getSms().setBillingRenewReminderTemplateCode("10009");
        msgProps.getSms().setBillingRenewPayFailedTemplateCode("10010");
        BillingProperties billingProps = new BillingProperties();
        billingProps.setReturnBaseUrl("");
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        TransactionTemplate immediateTx = immediateTx();

        // 1. 14 参生产构造器与 null 时钟构造器
        assertNotNull(new BillingSubscriptionNoticeService(
                noticeMapper, subMapper, subTx, membership, userDir, notifDispatch,
                emailSend, smsSend, renderer, aes, msgProps, billingProps, meters,
                mock(PlatformTransactionManager.class)));
        assertNotNull(new BillingSubscriptionNoticeService(
                noticeMapper, subMapper, subTx, membership, userDir, notifDispatch,
                emailSend, smsSend, renderer, aes, msgProps, billingProps, meters,
                immediateTx, null));

        BillingSubscriptionNoticeService svc = new BillingSubscriptionNoticeService(
                noticeMapper, subMapper, subTx, membership, userDir, notifDispatch,
                emailSend, smsSend, renderer, aes, msgProps, billingProps, meters,
                immediateTx, DAY_CLOCK);

        AtomicLong idSeq = new AtomicLong(200L);
        doAnswer(inv -> {
            BillingSubscriptionNoticeDO row = inv.getArgument(0);
            row.setId(idSeq.incrementAndGet());
            return 1;
        }).when(noticeMapper).insert(any(BillingSubscriptionNoticeDO.class));

        // 2. processDuePreRenewalNotice 边界（null、nextBillingAt 过期、未知 stage、T7 CAS=0、T3 顺延超扣款日、T3 空管理员）
        svc.processDuePreRenewalNotice(null);
        BillingSubscriptionDO sub = sampleSub("SUB_1", BillingSubscriptionStatus.ACTIVE);
        sub.setNextBillingAt(LocalDateTime.of(2026, 2, 20, 9, 0));
        svc.processDuePreRenewalNotice(sub);
        verify(subTx).advanceNoticeScheduleTx(sub, null, null);

        sub.setNextBillingAt(LocalDateTime.of(2026, 3, 1, 9, 0));
        sub.setNextNoticeStage("UNKNOWN");
        svc.processDuePreRenewalNotice(sub);

        sub.setNextNoticeStage("T7");
        when(subMapper.casAdvanceNoticeSchedule(eq("SUB_1"), eq(1L), eq("T3"), any())).thenReturn(0);
        svc.processDuePreRenewalNotice(sub);

        // T3 夜间且顺延 09:00 已不早于 nextBillingAt -> 清空计划
        BillingSubscriptionNoticeService nightSvc = new BillingSubscriptionNoticeService(
                noticeMapper, subMapper, subTx, membership, userDir, notifDispatch,
                emailSend, smsSend, renderer, aes, msgProps, billingProps, meters,
                immediateTx, Clock.fixed(Instant.parse("2026-02-28T18:00:00Z"), SHANGHAI));
        sub.setNextNoticeStage("T3");
        nightSvc.processDuePreRenewalNotice(sub);

        // T3 白天：CAS=0 与空管理员列表
        when(subMapper.casAdvanceNoticeSchedule("SUB_1", 1L, null, null)).thenReturn(0, 1);
        when(membership.listActiveAdminUserIds(100L)).thenReturn(List.of());
        svc.processDuePreRenewalNotice(sub);
        svc.processDuePreRenewalNotice(sub);

        // 3. dispatchPaymentFailedAlerts：null sub / 空管理员 / 异常隔离 / 已存在通知回填 requestId / DuplicateKey 并发
        svc.dispatchPaymentFailedAlerts(null, 2, 1, null, null);
        svc.dispatchPaymentFailedAlerts(sub, 2, 1, null, null);

        when(membership.listActiveAdminUserIds(100L)).thenReturn(Arrays.asList(null, 10L));
        BillingSubscriptionNoticeDO existingNoReqId = new BillingSubscriptionNoticeDO();
        existingNoReqId.setId(301L);
        existingNoReqId.setRequestId(null);
        existingNoReqId.setStatus("PENDING");
        existingNoReqId.setChannel("EMAIL");
        existingNoReqId.setNoticeType("PAY_FAILED");
        existingNoReqId.setRecipientUserId(10L);
        existingNoReqId.setTenantId(100L);
        existingNoReqId.setSubscriptionNo("SUB_1");
        when(noticeMapper.selectByNoticeKey("PF:SUB_1:c2:a1:u10:EMAIL")).thenReturn(existingNoReqId);
        // SMS insert 命中 DuplicateKey 并发回查
        BillingSubscriptionNoticeDO concurrentSms = new BillingSubscriptionNoticeDO();
        concurrentSms.setId(302L);
        concurrentSms.setRequestId(null);
        concurrentSms.setStatus("PENDING");
        concurrentSms.setChannel("SMS");
        concurrentSms.setNoticeType("PAY_FAILED");
        concurrentSms.setRecipientUserId(10L);
        concurrentSms.setTenantId(100L);
        concurrentSms.setSubscriptionNo("SUB_1");
        when(noticeMapper.selectByNoticeKey("PF:SUB_1:c2:a1:u10:SMS")).thenReturn(null, concurrentSms);
        doThrow(new DuplicateKeyException("dup")).when(noticeMapper).insert(any(BillingSubscriptionNoticeDO.class));
        when(userDir.findActiveUserContact(10L)).thenReturn(Optional.empty());

        svc.dispatchPaymentFailedAlerts(sub, 2, 1, null, "   ");
        verify(noticeMapper).updateRequestId(301L, "bn-301");
        verify(noticeMapper).updateRequestId(302L, "bn-302");
        verify(noticeMapper).markFinished(301L, "SKIPPED", "USER_INACTIVE");
        verify(noticeMapper).markFinished(302L, "SKIPPED", "USER_INACTIVE");

        // 4. dispatchSubscriptionUnboundNotice：各种 cancelSource 文案、排除原签约人、无剩余管理员、推送异常重排
        org.mockito.Mockito.reset(noticeMapper);
        doAnswer(inv -> {
            BillingSubscriptionNoticeDO row = inv.getArgument(0);
            row.setId(idSeq.incrementAndGet());
            return 1;
        }).when(noticeMapper).insert(any(BillingSubscriptionNoticeDO.class));

        svc.dispatchSubscriptionUnboundNotice(null, BillingSubscriptionCancelSource.PROVIDER_USER, null);
        svc.dispatchSubscriptionUnboundNotice(sub, null, null);

        when(membership.listActiveAdminUserIds(100L)).thenReturn(List.of(10L));
        svc.dispatchSubscriptionUnboundNotice(sub, BillingSubscriptionCancelSource.SUBSCRIBER_LEFT, 10L);
        verify(noticeMapper).markFinished(anyLong(), eq("SKIPPED"), eq("NO_REMAINING_ADMINS"));

        when(membership.listActiveAdminUserIds(100L)).thenReturn(List.of(10L, 20L));
        sub.setCurrentPeriodEnd(LocalDateTime.of(2026, 3, 1, 9, 0));
        for (BillingSubscriptionCancelSource cs : List.of(
                BillingSubscriptionCancelSource.SUBSCRIBER_REMOVED,
                BillingSubscriptionCancelSource.SUBSCRIBER_DEMOTED,
                BillingSubscriptionCancelSource.SUBSCRIBER_ACCOUNT_CLOSED,
                BillingSubscriptionCancelSource.PROVIDER_USER,
                BillingSubscriptionCancelSource.PLATFORM_ADMIN)) {
            svc.dispatchSubscriptionUnboundNotice(sub, cs, 10L);
        }
        verify(notifDispatch, org.mockito.Mockito.times(5)).createAndPushIfAbsent(any(NotificationEvent.class));

        // 推送抛异常触发重试排期；达到最大重试次数转 FAILED
        doThrow(new RuntimeException("push down")).when(notifDispatch).createAndPushIfAbsent(any());
        svc.dispatchSubscriptionUnboundNotice(sub, BillingSubscriptionCancelSource.TENANT_CLOSED, 10L);
        verify(noticeMapper).scheduleRetry(anyLong(), eq("RuntimeException"), any());

        // 5. retryPendingNotices：预算耗尽 / 空列表 / 订阅缺失 / IN_APP(T7 非活跃、T7 无管理员、SUB_UNBOUND 未知来源与重发) / 外部渠道
        svc.retryPendingNotices(10, System.nanoTime() - 1L);
        when(noticeMapper.selectDuePending(any(), eq(10))).thenReturn(List.of());
        svc.retryPendingNotices(10, System.nanoTime() + 60_000_000_000L);

        BillingSubscriptionNoticeDO nMissingSub = notice(401L, "IN_APP", "REMIND_7D", "SUB_GONE");
        BillingSubscriptionNoticeDO nT7Inactive = notice(402L, "IN_APP", "REMIND_7D", "SUB_INACT");
        BillingSubscriptionNoticeDO nT7NoAdmin = notice(403L, "IN_APP", "REMIND_7D", "SUB_ACT");
        BillingSubscriptionNoticeDO nUbBadSrc = notice(404L, "IN_APP", "SUB_UNBOUND", "SUB_INACT");
        BillingSubscriptionNoticeDO nUbOk = notice(405L, "IN_APP", "SUB_UNBOUND", "SUB_UB_OK");
        BillingSubscriptionNoticeDO nNoReq = notice(406L, "EMAIL", "PAY_FAILED", "SUB_ACT");
        nNoReq.setRequestId(" ");

        BillingSubscriptionDO subInact = sampleSub("SUB_INACT", BillingSubscriptionStatus.EXPIRED);
        BillingSubscriptionDO subAct = sampleSub("SUB_ACT", BillingSubscriptionStatus.ACTIVE);
        BillingSubscriptionDO subUbOk = sampleSub("SUB_UB_OK", BillingSubscriptionStatus.CANCELED_AT_PERIOD_END);
        subUbOk.setCancelSource(BillingSubscriptionCancelSource.PROVIDER_USER.name());

        when(subMapper.selectBySubscriptionNo("SUB_GONE")).thenReturn(null);
        when(subMapper.selectBySubscriptionNo("SUB_INACT")).thenReturn(subInact);
        when(subMapper.selectBySubscriptionNo("SUB_ACT")).thenReturn(subAct);
        when(subMapper.selectBySubscriptionNo("SUB_UB_OK")).thenReturn(subUbOk);
        when(membership.listActiveAdminUserIds(100L)).thenReturn(List.of());
        when(noticeMapper.selectDuePending(any(), eq(10)))
                .thenReturn(List.of(nMissingSub, nT7Inactive, nT7NoAdmin, nUbBadSrc, nUbOk, nNoReq));

        svc.retryPendingNotices(10, System.nanoTime() + 60_000_000_000L);
        verify(noticeMapper).markFinished(401L, "SKIPPED", "SUBSCRIPTION_MISSING");
        verify(noticeMapper).markFinished(402L, "SKIPPED", "SUBSCRIPTION_NOT_ACTIVE");
        verify(noticeMapper).markFinished(403L, "SKIPPED", "NO_ACTIVE_ADMINS");
        verify(noticeMapper).markFinished(404L, "SKIPPED", "UNKNOWN_CANCEL_SOURCE");
        verify(noticeMapper).markFinished(405L, "SKIPPED", "NO_REMAINING_ADMINS");
        verify(noticeMapper).markFinished(406L, "FAILED", "MISSING_REQUEST_ID");

        // 6. Email 与 SMS 跳过/异常分类全分支（disabled / 未绑定 / 解密失败 / 格式非法 / 缺模板 / DISABLED / 业务拒绝 / 重试耗尽）
        BillingSubscriptionNoticeDO nMail = notice(501L, "EMAIL", "REMIND_3D", "SUB_ACT");
        BillingSubscriptionNoticeDO nSms = notice(502L, "SMS", "PAY_FAILED", "SUB_ACT");
        nSms.setRetryCount(4);

        UserDirectoryPort.UserContactView blankContact = new UserDirectoryPort.UserContactView(
                10L, "u", "U", "", "", "", "", 1, 0, 100L);
        when(userDir.findActiveUserContact(10L)).thenReturn(Optional.of(blankContact));
        when(noticeMapper.selectDuePending(any(), eq(10))).thenReturn(List.of(nMail, nSms));
        svc.retryPendingNotices(10, System.nanoTime() + 60_000_000_000L);
        verify(noticeMapper).markFinished(501L, "SKIPPED", "EMAIL_NOT_BOUND");
        verify(noticeMapper).markFinished(502L, "SKIPPED", "PHONE_NOT_BOUND");

        // 解密异常 -> INVALID
        UserDirectoryPort.UserContactView encContact = new UserDirectoryPort.UserContactView(
                10L, "u", "U", "enc_p", "hp", "enc_e", "he", 1, 0, 100L);
        when(userDir.findActiveUserContact(10L)).thenReturn(Optional.of(encContact));
        when(aes.decrypt(anyString())).thenThrow(new IllegalArgumentException("bad cipher"));
        svc.retryPendingNotices(10, System.nanoTime() + 60_000_000_000L);
        verify(noticeMapper).markFinished(501L, "SKIPPED", "EMAIL_INVALID");
        verify(noticeMapper).markFinished(502L, "SKIPPED", "PHONE_INVALID");

        // Email disabled / SMS disabled / SMS template missing
        msgProps.getEmail().setProvider("disabled");
        msgProps.getSms().setProvider("disabled");
        svc.retryPendingNotices(10, System.nanoTime() + 60_000_000_000L);
        verify(noticeMapper).markFinished(501L, "SKIPPED", "EMAIL_DISABLED");
        verify(noticeMapper).markFinished(502L, "SKIPPED", "SMS_DISABLED");

        msgProps.getEmail().setProvider("mailpit");
        msgProps.getSms().setProvider("sms-dev");
        msgProps.getSms().setBillingRenewPayFailedTemplateCode("");
        org.mockito.Mockito.doReturn("ok@example.com").when(aes).decrypt("enc_e");
        org.mockito.Mockito.doReturn("13800138000").when(aes).decrypt("enc_p");
        doThrow(new ServerException(MessagingErrorCode.DISABLED)).when(emailSend).send(any());
        svc.retryPendingNotices(10, System.nanoTime() + 60_000_000_000L);
        verify(noticeMapper).markFinished(501L, "SKIPPED", MessagingErrorCode.DISABLED.code());
        verify(noticeMapper).markFinished(502L, "SKIPPED", "SMS_TEMPLATE_MISSING");

        // Email 非重试业务拒绝（ClientException）+ SMS 遇 RuntimeException 且第 5 次耗尽转 FAILED
        msgProps.getSms().setBillingRenewPayFailedTemplateCode("10010");
        doThrow(new ClientException(MessagingErrorCode.REJECTED)).when(emailSend).send(any());
        doThrow(new RuntimeException("socket timeout")).when(smsSend).send(any());
        svc.retryPendingNotices(10, System.nanoTime() + 60_000_000_000L);
        verify(noticeMapper).markFinished(501L, "FAILED", MessagingErrorCode.REJECTED.code());
        verify(noticeMapper).markFinished(502L, "FAILED", "RuntimeException");

        // Email 遇 RuntimeException 走 handleRetryableFailure，SMS 正常发送成功
        doThrow(new RuntimeException("smtp err")).when(emailSend).send(any());
        org.mockito.Mockito.doReturn(null).when(smsSend).send(any());
        nSms.setRetryCount(0);
        svc.retryPendingNotices(10, System.nanoTime() + 60_000_000_000L);
        verify(noticeMapper).markFinished(502L, "ACCEPTED", null);

        // sanitizeParam 全边界（空、仅嵌套占位符剔除后为空、超长截断）
        assertEquals("fb", BillingSubscriptionNoticeService.sanitizeParam(null, "fb", 10));
        assertEquals("fb", BillingSubscriptionNoticeService.sanitizeParam("$${{", "fb", 10));
        assertEquals("abc", BillingSubscriptionNoticeService.sanitizeParam("abcdef", "fb", 3));
    }

    @Test
    void noticeServiceCoversErrorIsolationNullAdminsSubLeftAndRetryExceptions() {
        BillingSubscriptionNoticeMapper noticeMapper = mock(BillingSubscriptionNoticeMapper.class);
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingSubscriptionTxService subTx = mock(BillingSubscriptionTxService.class);
        TenantMembershipPort membership = mock(TenantMembershipPort.class);
        UserDirectoryPort userDir = mock(UserDirectoryPort.class);
        NotificationDispatchPort notifDispatch = mock(NotificationDispatchPort.class);
        EmailSendService emailSend = mock(EmailSendService.class);
        SmsSendService smsSend = mock(SmsSendService.class);
        EmailTemplateRenderer renderer = mock(EmailTemplateRenderer.class);
        AesUtil aes = mock(AesUtil.class);
        BillingProperties billingProps = new BillingProperties();
        MessagingProperties msgProps = new MessagingProperties();

        TransactionTemplate tx = immediateTx();
        Clock clock = Clock.fixed(Instant.parse("2026-03-01T02:00:00Z"), SHANGHAI);
        BillingSubscriptionNoticeService svc = new BillingSubscriptionNoticeService(
                noticeMapper, subMapper, subTx, membership, userDir, notifDispatch, emailSend, smsSend,
                renderer, aes, msgProps, billingProps, new SimpleMeterRegistry(), tx, clock);

        BillingSubscriptionDO sub = new BillingSubscriptionDO();
        sub.setSubscriptionNo("SUB_ISO");
        sub.setTenantId(100L);
        sub.setPlanTier("STANDARD");
        sub.setProvider("STRIPE");
        sub.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        sub.setCycleSeq(1);
        sub.setCurrency("USD");
        sub.setRecurringAmountMinor(4200L);
        sub.setNextBillingAt(LocalDateTime.of(2026, 3, 3, 10, 0));

        // 1. T-3 提醒含 null adminId 且 dispatchExternalNoticeSafely 捕获外发前异常
        when(membership.listActiveAdminUserIds(100L)).thenReturn(Arrays.asList(null, 10L));
        when(noticeMapper.selectByNoticeKey(anyString())).thenReturn(null);
        doAnswer(inv -> {
            BillingSubscriptionNoticeDO row = inv.getArgument(0);
            row.setId(700L);
            return 1;
        }).when(noticeMapper).insert(any());
        doThrow(new RuntimeException("user dir down")).when(userDir).findActiveUserContact(10L);
        svc.processDuePreRenewalNotice(sub);
        verify(subTx).advanceNoticeScheduleTx(eq(sub), isNull(), isNull());

        // 2. dispatchPaymentFailedAlerts：email 与 sms 入库各自抛异常均隔离不影响继续执行
        doThrow(new RuntimeException("db insert err")).when(noticeMapper).insert(any());
        svc.dispatchPaymentFailedAlerts(sub, 2, 1, null, null);

        // 3. dispatchSubscriptionUnboundNotice：SUBSCRIBER_LEFT + currentPeriodEnd=null + 已存在非 PENDING 记录直接返回
        BillingSubscriptionNoticeDO existingAccepted = new BillingSubscriptionNoticeDO();
        existingAccepted.setId(701L);
        existingAccepted.setStatus("ACCEPTED");
        when(noticeMapper.selectByNoticeKey("UB:SUB_ISO:SUBSCRIBER_LEFT")).thenReturn(existingAccepted);
        svc.dispatchSubscriptionUnboundNotice(sub, BillingSubscriptionCancelSource.SUBSCRIBER_LEFT, 10L);

        sub.setCycleSeq(null);
        sub.setCurrentPeriodEnd(null);
        when(noticeMapper.selectByNoticeKey("UB:SUB_ISO:SUBSCRIBER_LEFT")).thenReturn(null);
        doAnswer(inv -> {
            BillingSubscriptionNoticeDO row = inv.getArgument(0);
            row.setId(702L);
            return 1;
        }).when(noticeMapper).insert(any());
        when(membership.listActiveAdminUserIds(100L)).thenReturn(List.of(20L));
        when(membership.findTenant(100L, false)).thenReturn(Optional.empty());
        svc.dispatchSubscriptionUnboundNotice(sub, BillingSubscriptionCancelSource.SUBSCRIBER_LEFT, 10L);
        verify(notifDispatch).createAndPushIfAbsent(any(NotificationEvent.class));

        // 4. retryPendingNotices：T-7 站内信发送异常走重试 + 单条异常隔离 + 预算超时提前退出
        sub.setCycleSeq(1);
        BillingSubscriptionNoticeDO t7 = new BillingSubscriptionNoticeDO();
        t7.setId(703L);
        t7.setSubscriptionNo("SUB_ISO");
        t7.setCycleSeq(1);
        t7.setNoticeType("REMIND_7D");
        t7.setChannel("IN_APP");
        t7.setStatus("PENDING");
        t7.setNotificationId(888L);
        BillingSubscriptionNoticeDO badItem = new BillingSubscriptionNoticeDO();
        badItem.setId(704L);
        badItem.setSubscriptionNo("SUB_BOOM");
        badItem.setChannel("IN_APP");
        badItem.setStatus("PENDING");

        when(noticeMapper.selectDuePending(any(), eq(10))).thenReturn(List.of(t7, badItem));
        when(subMapper.selectBySubscriptionNo("SUB_ISO")).thenReturn(sub);
        when(subMapper.selectBySubscriptionNo("SUB_BOOM")).thenThrow(new RuntimeException("sql err"));
        doThrow(new RuntimeException("push err")).when(notifDispatch).createAndPushIfAbsent(any());
        svc.retryPendingNotices(10, System.nanoTime() + 60_000_000_000L);
        verify(noticeMapper).scheduleRetry(eq(703L), eq("RuntimeException"), any());

        // 预算已耗尽直接返回
        svc.retryPendingNotices(10, System.nanoTime() - 1L);
    }

    @Test
    void eligibilityCoversAllRejectionAndAllowBranches() {
        BillingSubscriptionNoticeMapper noticeMapper = mock(BillingSubscriptionNoticeMapper.class);
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        TenantMembershipPort membership = mock(TenantMembershipPort.class);
        UserDirectoryPort userDir = mock(UserDirectoryPort.class);
        SendRecordStore recordStore = mock(SendRecordStore.class);

        BillingSubscriptionNoticeEligibility elig = new BillingSubscriptionNoticeEligibility(
                noticeMapper, subMapper, membership, userDir, recordStore);

        // 2 参 verify：支持场景返 ATTEMPT_CONTEXT_REQUIRED，不支持场景返 null
        assertNull(elig.verify("OTHER_SCENE", "bn-1"));
        assertEquals("ATTEMPT_CONTEXT_REQUIRED",
                elig.verify(BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1").errorCode());

        // 3 参 verify：不支持场景 / 空上下文 / 通知缺失 / 场景不匹配 / 渠道不匹配 / 租户停用 / 非管理员 / 订阅缺失 / T3 校验 / 锁冲突
        SendAttemptContext okEmailAttempt = new SendAttemptContext(MessageChannel.EMAIL, 1L, "tok", 1, "ehash");
        assertNull(elig.verify("OTHER_SCENE", "bn-1", okEmailAttempt));
        assertEquals("ATTEMPT_CONTEXT_REQUIRED", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1",
                new SendAttemptContext(MessageChannel.EMAIL, 1L, " ", 1, "ehash")).errorCode());
        assertEquals("ATTEMPT_CONTEXT_REQUIRED", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1",
                new SendAttemptContext(MessageChannel.EMAIL, 1L, "tok", 0, "ehash")).errorCode());

        assertEquals("NOTICE_MISSING", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-missing", okEmailAttempt).errorCode());

        BillingSubscriptionNoticeDO n = notice(1L, "EMAIL", "REMIND_3D", "SUB_1");
        n.setCycleSeq(1);
        when(noticeMapper.selectByRequestId("bn-1")).thenReturn(n);

        assertEquals("SCENE_MISMATCH", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_PAY_FAILED, "bn-1", okEmailAttempt).errorCode());
        assertEquals("CHANNEL_MISMATCH", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1",
                new SendAttemptContext(MessageChannel.SMS, 1L, "tok", 1, "ehash")).errorCode());

        when(membership.findTenant(100L, true)).thenReturn(Optional.empty());
        assertEquals("TENANT_INACTIVE", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1", okEmailAttempt).errorCode());

        when(membership.findTenant(100L, true)).thenReturn(Optional.of(
                new TenantAccessPort.TenantSnapshot(100L, "T", "TEAM", TenantPlanTier.STANDARD,
                        1L, 10L, 1, 60, 60000, 1, 1, 1)));
        when(membership.recipientRole(100L, 10L)).thenReturn("MEMBER");
        assertEquals("RECIPIENT_NOT_ADMIN", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1", okEmailAttempt).errorCode());

        when(membership.recipientRole(100L, 10L)).thenReturn("ADMIN");
        when(userDir.findActiveUserContact(10L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserContactView(10L, "a", "A", "ep", "phash", "ee", "ehash", 1, 0, 100L)));
        when(subMapper.selectBySubscriptionNo("SUB_1")).thenReturn(null);
        assertEquals("SUBSCRIPTION_MISSING", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1", okEmailAttempt).errorCode());

        BillingSubscriptionDO sub = sampleSub("SUB_1", BillingSubscriptionStatus.PAST_DUE);
        when(subMapper.selectBySubscriptionNo("SUB_1")).thenReturn(sub);
        assertEquals("SUBSCRIPTION_NOT_ACTIVE", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1", okEmailAttempt).errorCode());

        sub.setStatus(BillingSubscriptionStatus.ACTIVE.name());
        sub.setCycleSeq(2);
        assertEquals("SUBSCRIPTION_NOT_ACTIVE", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1", okEmailAttempt).errorCode());

        sub.setCycleSeq(1);
        when(recordStore.lockAttempt(anyString(), eq("bn-1"), eq(10L), eq(100L), any())).thenReturn(false, true);
        assertEquals("SEND_ATTEMPT_CHANGED", elig.verify(
                BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1", okEmailAttempt).errorCode());
        assertNull(elig.verify(BillingSubscriptionNoticeEligibility.SCENE_RENEW_REMINDER, "bn-1", okEmailAttempt));
    }

    private static BillingSubscriptionDO sampleSub(String subNo, BillingSubscriptionStatus status) {
        BillingSubscriptionDO s = new BillingSubscriptionDO();
        s.setSubscriptionNo(subNo);
        s.setTenantId(100L);
        s.setSubscriberUserId(10L);
        s.setPlanTier("STANDARD");
        s.setProvider("ALIPAY");
        s.setCurrency("CNY");
        s.setRecurringAmountMinor(29900L);
        s.setStatus(status.name());
        s.setCycleSeq(1);
        s.setVersion(1L);
        return s;
    }

    private static BillingSubscriptionNoticeDO notice(Long id, String channel, String type, String subNo) {
        BillingSubscriptionNoticeDO n = new BillingSubscriptionNoticeDO();
        n.setId(id);
        n.setRequestId("bn-" + id);
        n.setNotificationId(1000L + id);
        n.setSubscriptionNo(subNo);
        n.setTenantId(100L);
        n.setCycleSeq(1);
        n.setNoticeType(type);
        n.setChannel(channel);
        n.setRecipientUserId(10L);
        n.setBillingDateText("3月1日");
        n.setAmountText("¥299.00");
        n.setStatus("PENDING");
        n.setRetryCount(0);
        return n;
    }

    private static TransactionTemplate immediateTx() {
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
