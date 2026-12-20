package com.yonagi.verse.modules.billing.infra.adapter;

import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.service.BillingRemoteUnbindExecutor;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionNoticeService;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionTxService;
import com.yonagi.verse.modules.identity.api.UserClosedAsyncCleaner;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 账号注销后的异步幂等兜底清理器（{@code order = 30}，位于 {@code TenantUserClosedAsyncCleaner order = 20} 之后）：
 * 补齐任何因进程崩溃遗留的订阅冻结、宽限期清理、远程解约与站内信提醒。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BillingUserClosedAsyncCleaner implements UserClosedAsyncCleaner {

    private static final int ORDER = 30;

    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingSubscriptionTxService subscriptionTxService;
    private final BillingRemoteUnbindExecutor remoteUnbindExecutor;
    private final BillingSubscriptionNoticeService noticeService;
    private final TenantPlanFulfillmentPort tenantFulfillmentPort;

    @Override
    public int order() {
        return ORDER;
    }

    @Override
    public void cleanClosedUser(Long userId) {
        if (userId == null) {
            return;
        }
        // 1. 冻结任何异常残留的生命周期受管订阅（独立事务防无事务上下文丢失更新）。
        List<BillingSubscriptionDO> remaining = subscriptionMapper.selectLifecycleManagedBySubscriber(userId);
        if (remaining != null && !remaining.isEmpty()) {
            List<BillingSubscriptionTxService.FrozenSubscription> frozen =
                    subscriptionTxService.freezeSubscriptionsInNewTx(
                            remaining, BillingSubscriptionCancelSource.SUBSCRIBER_ACCOUNT_CLOSED, false, false);
            for (BillingSubscriptionTxService.FrozenSubscription item : frozen) {
                compensateAccountClosedSideEffects(
                        item.subscription(), item.wasPastDue(), item.needsRemoteUnbind(), userId);
            }
        }

        // 2. B-10 崩溃兜底：同步 Phase 4 已置为 CANCELED_AT_PERIOD_END/SIGN_FAILED 但 afterCommit 前崩溃的订阅，
        // 幂等补齐 plan_grace_until 清理、远程解约与解绑站内信（均天然幂等）。
        List<BillingSubscriptionDO> alreadyFrozen = subscriptionMapper.selectAccountClosedBySubscriber(userId);
        if (alreadyFrozen == null || alreadyFrozen.isEmpty()) {
            return;
        }
        for (BillingSubscriptionDO sub : alreadyFrozen) {
            boolean hadGrace = sub.getGraceUntil() != null;
            boolean pendingUnbind = Integer.valueOf(1).equals(sub.getPendingRemoteUnbind());
            compensateAccountClosedSideEffects(sub, hadGrace, pendingUnbind, userId);
        }
    }

    private void compensateAccountClosedSideEffects(BillingSubscriptionDO sub,
                                                    boolean clearGrace,
                                                    boolean executeUnbind,
                                                    Long closedUserId) {
        if (clearGrace) {
            try {
                tenantFulfillmentPort.updatePlanGraceUntil(sub.getTenantId(), null);
            } catch (RuntimeException ex) {
                log.warn("billing_user_closed_clear_grace_failed tenantId={} subNo={}",
                        sub.getTenantId(), sub.getSubscriptionNo(), ex);
            }
        }
        if (executeUnbind) {
            try {
                remoteUnbindExecutor.executeUnbindBySubscriptionNo(sub.getSubscriptionNo());
            } catch (RuntimeException ex) {
                log.warn("billing_user_closed_remote_unbind_failed subNo={}", sub.getSubscriptionNo(), ex);
            }
        }
        try {
            noticeService.dispatchSubscriptionUnboundNotice(
                    sub, BillingSubscriptionCancelSource.SUBSCRIBER_ACCOUNT_CLOSED, closedUserId);
        } catch (RuntimeException ex) {
            log.warn("billing_user_closed_unbound_notice_failed subNo={}", sub.getSubscriptionNo(), ex);
        }
    }
}
