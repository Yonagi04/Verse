package com.yonagi.verse.modules.billing.infra.adapter;

import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.service.BillingRemoteUnbindExecutor;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionNoticeService;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionTxService;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.api.TenantSubscriptionLifecyclePort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/**
 * 租户生命周期事件（签约人退出/移出/降权、租户关闭、免支付直连升级、到期降级归档）向计费订阅域的同步适配实现。
 *
 * <p>严格遵循全局锁序 {@code t_tenant -> t_user_tenant -> t_user -> t_billing_subscription}：
 * 事务内仅冻结本地订阅并登记 {@code pending_remote_unbind=1}，远程解约、宽限期清理与站内信提醒统一在事务提交后执行。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BillingSubscriptionLifecycleAdapter implements TenantSubscriptionLifecyclePort {

    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingSubscriptionTxService subscriptionTxService;
    private final BillingRemoteUnbindExecutor remoteUnbindExecutor;
    private final BillingSubscriptionNoticeService noticeService;
    private final TenantPlanFulfillmentPort tenantFulfillmentPort;

    @Override
    public void onSubscriberAccessRevokedInTx(Long tenantId, Long userId, String reasonCode) {
        if (tenantId == null || userId == null) {
            return;
        }
        BillingSubscriptionCancelSource source = BillingSubscriptionCancelSource.fromCode(reasonCode);
        if (source == null) {
            source = BillingSubscriptionCancelSource.SUBSCRIBER_LEFT;
        }
        List<BillingSubscriptionDO> subs = subscriptionMapper.selectLifecycleManagedByTenantAndSubscriberForUpdate(
                tenantId, userId);
        List<BillingSubscriptionTxService.FrozenSubscription> frozen =
                subscriptionTxService.freezeSubscriptionsInCurrentTx(subs, source, false, true);
        if (frozen.isEmpty()) {
            return;
        }
        BillingSubscriptionCancelSource finalSource = source;
        runAfterCommit(() -> {
            for (BillingSubscriptionTxService.FrozenSubscription item : frozen) {
                if (item.wasPastDue()) {
                    try {
                        tenantFulfillmentPort.updatePlanGraceUntil(item.subscription().getTenantId(), null);
                    } catch (RuntimeException ex) {
                        log.warn("billing_lifecycle_clear_grace_failed tenantId={}",
                                item.subscription().getTenantId(), ex);
                    }
                }
                if (item.needsRemoteUnbind()) {
                    try {
                        remoteUnbindExecutor.executeUnbindBySubscriptionNo(item.subscription().getSubscriptionNo());
                    } catch (RuntimeException ex) {
                        log.warn("billing_lifecycle_remote_unbind_failed subNo={}",
                                item.subscription().getSubscriptionNo(), ex);
                    }
                }
                try {
                    noticeService.dispatchSubscriptionUnboundNotice(item.subscription(), finalSource, userId);
                } catch (RuntimeException ex) {
                    log.warn("billing_lifecycle_unbound_notice_failed subNo={}",
                            item.subscription().getSubscriptionNo(), ex);
                }
            }
        });
    }

    @Override
    public void onTenantClosedInTx(Long tenantId) {
        if (tenantId == null) {
            return;
        }
        List<BillingSubscriptionDO> subs = subscriptionMapper.selectLifecycleManagedByTenantForUpdate(tenantId);
        List<BillingSubscriptionTxService.FrozenSubscription> frozen =
                subscriptionTxService.freezeSubscriptionsInCurrentTx(
                        subs, BillingSubscriptionCancelSource.TENANT_CLOSED, false, false);
        if (frozen.isEmpty()) {
            return;
        }
        runAfterCommit(() -> {
            for (BillingSubscriptionTxService.FrozenSubscription item : frozen) {
                if (item.needsRemoteUnbind()) {
                    try {
                        remoteUnbindExecutor.executeUnbindBySubscriptionNo(item.subscription().getSubscriptionNo());
                    } catch (RuntimeException ex) {
                        log.warn("billing_tenant_closed_remote_unbind_failed subNo={}",
                                item.subscription().getSubscriptionNo(), ex);
                    }
                }
            }
        });
    }

    @Override
    public void onPlanDirectlyUpgradedInTx(Long tenantId, TenantPlanTier targetPlan) {
        if (tenantId == null || targetPlan == null) {
            return;
        }
        List<BillingSubscriptionDO> managed = subscriptionMapper.selectLifecycleManagedByTenantForUpdate(tenantId);
        if (managed == null || managed.isEmpty()) {
            return;
        }
        List<BillingSubscriptionDO> lowerSubs = managed.stream()
                .filter(sub -> {
                    TenantPlanTier subTier = TenantPlanTier.fromCode(sub.getPlanTier());
                    return subTier != null && targetPlan.isHigherThan(subTier);
                })
                .toList();
        List<BillingSubscriptionTxService.FrozenSubscription> frozen =
                subscriptionTxService.freezeSubscriptionsInCurrentTx(
                        lowerSubs, BillingSubscriptionCancelSource.PLAN_UPGRADED, true, true);
        if (frozen.isEmpty()) {
            return;
        }
        runAfterCommit(() -> {
            for (BillingSubscriptionTxService.FrozenSubscription item : frozen) {
                if (item.wasPastDue()) {
                    try {
                        tenantFulfillmentPort.updatePlanGraceUntil(item.subscription().getTenantId(), null);
                    } catch (RuntimeException ex) {
                        log.warn("billing_direct_upgrade_clear_grace_failed tenantId={}",
                                item.subscription().getTenantId(), ex);
                    }
                }
                if (item.needsRemoteUnbind()) {
                    try {
                        remoteUnbindExecutor.executeUnbindBySubscriptionNo(item.subscription().getSubscriptionNo());
                    } catch (RuntimeException ex) {
                        log.warn("billing_direct_upgrade_remote_unbind_failed subNo={}",
                                item.subscription().getSubscriptionNo(), ex);
                    }
                }
            }
        });
    }

    @Override
    public void onTenantPlanDowngradedInTx(Long tenantId) {
        // B-05：归档已解绑订阅并彻底终止/解绑残留 ACTIVE/PAST_DUE/PENDING_SIGN，释放 uk_active_tenant 阻断月扣月退死循环。
        List<BillingSubscriptionTxService.FrozenSubscription> terminated =
                subscriptionTxService.terminateAllOnDowngradeInCurrentTx(tenantId);
        if (terminated == null || terminated.isEmpty()) {
            return;
        }
        runAfterCommit(() -> {
            for (BillingSubscriptionTxService.FrozenSubscription item : terminated) {
                if (item.needsRemoteUnbind()) {
                    try {
                        remoteUnbindExecutor.executeUnbindBySubscriptionNo(item.subscription().getSubscriptionNo());
                    } catch (RuntimeException ex) {
                        log.warn("billing_downgrade_remote_unbind_failed subNo={}",
                                item.subscription().getSubscriptionNo(), ex);
                    }
                }
            }
        });
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        action.run();
                    } catch (RuntimeException ex) {
                        log.warn("billing_lifecycle_after_commit_failed type={}", ex.getClass().getSimpleName(), ex);
                    }
                }
            });
        } else {
            action.run();
        }
    }
}
