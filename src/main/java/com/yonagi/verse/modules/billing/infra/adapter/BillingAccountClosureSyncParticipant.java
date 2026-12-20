package com.yonagi.verse.modules.billing.infra.adapter;

import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.service.BillingRemoteUnbindExecutor;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionNoticeService;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionTxService;
import com.yonagi.verse.modules.identity.api.AccountClosureSyncParticipant;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/**
 * 账号注销同步参与方（{@code order = 20}，位于租户注销参与方之后）：
 *
 * <p>严格遵守全局锁序 {@code t_tenant -> t_user_tenant -> t_user -> t_billing_subscription}：
 * <ul>
 *     <li>Phase 1/3 为空操作；</li>
 *     <li>Phase 4（{@link #onAccountClosedInTx}）仅在持 {@code t_user} 锁之后更新 {@code t_billing_subscription}，
 *     <strong>严禁读写或加锁 {@code t_tenant}</strong>，杜绝与租户写事务的 AB-BA 死锁；</li>
 *     <li>清理 {@code t_tenant.plan_grace_until}、渠道远程解约与其余管理员站内信统一在 {@code afterCommit} 独立执行，
 *     并由 {@link BillingUserClosedAsyncCleaner} 幂等兜底。</li>
 * </ul></p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BillingAccountClosureSyncParticipant implements AccountClosureSyncParticipant {

    private static final int ORDER = 20;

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
    public void onAccountClosedInTx(Long userId, Object lockToken) {
        if (userId == null) {
            return;
        }
        List<BillingSubscriptionDO> subs = subscriptionMapper.selectLifecycleManagedBySubscriberForUpdate(userId);
        // recordActivity = false：Phase 4 严禁访问 t_tenant，确保严格锁序零死锁。
        List<BillingSubscriptionTxService.FrozenSubscription> frozen =
                subscriptionTxService.freezeSubscriptionsInCurrentTx(
                        subs, BillingSubscriptionCancelSource.SUBSCRIBER_ACCOUNT_CLOSED, false, false);
        if (frozen.isEmpty()) {
            return;
        }
        Runnable postCommit = () -> {
            for (BillingSubscriptionTxService.FrozenSubscription item : frozen) {
                if (item.wasPastDue()) {
                    try {
                        tenantFulfillmentPort.updatePlanGraceUntil(item.subscription().getTenantId(), null);
                    } catch (RuntimeException ex) {
                        log.warn("billing_account_closure_clear_grace_failed tenantId={}",
                                item.subscription().getTenantId(), ex);
                    }
                }
                if (item.needsRemoteUnbind()) {
                    try {
                        remoteUnbindExecutor.executeUnbindBySubscriptionNo(item.subscription().getSubscriptionNo());
                    } catch (RuntimeException ex) {
                        log.warn("billing_account_closure_remote_unbind_failed subNo={}",
                                item.subscription().getSubscriptionNo(), ex);
                    }
                }
                try {
                    noticeService.dispatchSubscriptionUnboundNotice(
                            item.subscription(), BillingSubscriptionCancelSource.SUBSCRIBER_ACCOUNT_CLOSED, userId);
                } catch (RuntimeException ex) {
                    log.warn("billing_account_closure_unbound_notice_failed subNo={}",
                            item.subscription().getSubscriptionNo(), ex);
                }
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        postCommit.run();
                    } catch (RuntimeException ex) {
                        log.warn("billing_account_closure_after_commit_failed userId={}", userId, ex);
                    }
                }
            });
        } else {
            postCommit.run();
        }
    }
}
