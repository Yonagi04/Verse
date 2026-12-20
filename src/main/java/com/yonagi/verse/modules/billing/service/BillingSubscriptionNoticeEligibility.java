package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.messaging.MessageChannel;
import com.yonagi.verse.common.messaging.MessageSendAttemptPolicy;
import com.yonagi.verse.common.messaging.MessageSendEligibility;
import com.yonagi.verse.common.messaging.MessageSubmissionStatus;
import com.yonagi.verse.common.messaging.SendAttemptContext;
import com.yonagi.verse.common.messaging.SendRecordStore;
import com.yonagi.verse.common.messaging.model.MessageSubmissionRespDTO;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionNoticeDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionNoticeMapper;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Set;

/**
 * 自动续费邮件/短信真实外发前资格复核器（接入 {@link MessageSendEligibility} SPI）。
 *
 * <p>复核规则：
 * <ul>
 *     <li>{@code BILLING_RENEW_REMINDER}：租户仍启用、收件人仍为有效管理员、联系方式哈希未变更、订阅仍为 {@code ACTIVE} 且同周期；</li>
 *     <li>{@code BILLING_RENEW_PAY_FAILED}：租户仍启用、收件人仍为有效管理员、联系方式哈希未变更、订阅处于 {@code PAST_DUE} 或 {@code EXPIRED}
 *     （保障第 6 次失败转 {@code EXPIRED} 后的终次预警不被误杀，若已扣款恢复 {@code ACTIVE} 则取消外发）。</li>
 * </ul></p>
 */
@Service
@RequiredArgsConstructor
public class BillingSubscriptionNoticeEligibility implements MessageSendEligibility {

    public static final String SCENE_RENEW_REMINDER = "BILLING_RENEW_REMINDER";
    public static final String SCENE_RENEW_PAY_FAILED = "BILLING_RENEW_PAY_FAILED";

    private static final Set<String> SUPPORTED_SCENES = Set.of(SCENE_RENEW_REMINDER, SCENE_RENEW_PAY_FAILED);
    private static final Set<String> ADMIN_ROLES = Set.of("ADMIN", "SUPER_ADMIN");

    private final BillingSubscriptionNoticeMapper noticeMapper;
    private final BillingSubscriptionMapper subscriptionMapper;
    private final TenantMembershipPort tenantMembership;
    private final UserDirectoryPort userDirectory;
    private final SendRecordStore sendRecordStore;

    @Override
    public MessageSubmissionRespDTO verify(String scene, String requestId) {
        return supports(scene) ? cancelled("ATTEMPT_CONTEXT_REQUIRED") : null;
    }

    @Override
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public MessageSubmissionRespDTO verify(String scene, String requestId, SendAttemptContext attempt) {
        if (!supports(scene)) {
            return null;
        }
        if (!MessageSendAttemptPolicy.hasRecordIdentity(attempt)
                || attempt.executionToken() == null || attempt.executionToken().isBlank()
                || attempt.attemptCount() == null || attempt.attemptCount() <= 0) {
            return cancelled("ATTEMPT_CONTEXT_REQUIRED");
        }
        BillingSubscriptionNoticeDO notice = noticeMapper.selectByRequestId(requestId);
        if (notice == null) {
            return cancelled("NOTICE_MISSING");
        }
        String expectedScene = BillingSubscriptionNoticeService.NOTICE_TYPE_REMIND_3D.equals(notice.getNoticeType())
                ? SCENE_RENEW_REMINDER
                : (BillingSubscriptionNoticeService.NOTICE_TYPE_PAY_FAILED.equals(notice.getNoticeType())
                ? SCENE_RENEW_PAY_FAILED : null);
        if (!scene.equals(expectedScene)) {
            return cancelled("SCENE_MISMATCH");
        }
        if (!attempt.channel().name().equals(notice.getChannel())) {
            return cancelled("CHANNEL_MISMATCH");
        }

        if (tenantMembership.findTenant(notice.getTenantId(), true).isEmpty()) {
            return cancelled("TENANT_INACTIVE");
        }
        String role = tenantMembership.recipientRole(notice.getTenantId(), notice.getRecipientUserId());
        if (role == null || !ADMIN_ROLES.contains(role)) {
            return cancelled("RECIPIENT_NOT_ADMIN");
        }

        UserDirectoryPort.UserContactView contact = userDirectory.findActiveUserContact(notice.getRecipientUserId())
                .orElse(null);
        String currentHash = contact == null ? null
                : (attempt.channel() == MessageChannel.SMS ? contact.phoneHash() : contact.emailHash());
        if (currentHash == null || currentHash.isBlank() || !currentHash.equals(attempt.recipientHash())) {
            return cancelled("CONTACT_CHANGED");
        }

        BillingSubscriptionDO sub = subscriptionMapper.selectBySubscriptionNo(notice.getSubscriptionNo());
        if (sub == null) {
            return cancelled("SUBSCRIPTION_MISSING");
        }
        BillingSubscriptionStatus subStatus = BillingSubscriptionStatus.fromCode(sub.getStatus());
        if (SCENE_RENEW_REMINDER.equals(scene)) {
            if (subStatus != BillingSubscriptionStatus.ACTIVE
                    || !Objects.equals(sub.getCycleSeq(), notice.getCycleSeq())) {
                return cancelled("SUBSCRIPTION_NOT_ACTIVE");
            }
        } else {
            // PAY_FAILED：允许 PAST_DUE 以及因宽限期重试耗尽刚转 EXPIRED 的终次预警（I-09，排除其他原因 EXPIRED）。
            boolean allowedFailureState = subStatus == BillingSubscriptionStatus.PAST_DUE
                    || (subStatus == BillingSubscriptionStatus.EXPIRED
                    && BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED.name().equals(sub.getCancelSource()));
            int expectedTargetCycle = (sub.getCycleSeq() == null ? 1 : sub.getCycleSeq()) + 1;
            if (!allowedFailureState || !Objects.equals(expectedTargetCycle, notice.getCycleSeq())) {
                return cancelled("SUBSCRIPTION_RECOVERED_OR_CHANGED");
            }
        }

        if (!sendRecordStore.lockAttempt(scene, requestId, notice.getRecipientUserId(), notice.getTenantId(), attempt)) {
            return cancelled("SEND_ATTEMPT_CHANGED");
        }
        return null;
    }

    private boolean supports(String scene) {
        return scene != null && SUPPORTED_SCENES.contains(scene);
    }

    private static MessageSubmissionRespDTO cancelled(String reason) {
        return new MessageSubmissionRespDTO(MessageSubmissionStatus.CANCELLED, null, null, reason);
    }
}
