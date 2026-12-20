package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.billing.domain.BillingCycle;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingOrderNoGenerator;
import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingOrderType;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingRefundNoGenerator;
import com.yonagi.verse.modules.billing.domain.BillingRefundStatus;
import com.yonagi.verse.modules.billing.domain.BillingRemoteUnbindMode;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionSchedulePolicy;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingPromoUsageDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingPromoUsageMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 月付自动续费订阅协议独立数据库事务服务（严格不执行远程支付 HTTP 或外发短信/邮件调用）。
 */
@Slf4j
@Service
public class BillingSubscriptionTxService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> ADMIN_ROLES = Set.of("ADMIN", "SUPER_ADMIN");
    private static final long[] UNBIND_RETRY_BACKOFF_SECONDS = {30L, 60L, 180L, 600L, 1800L, 3600L};
    private static final int MAX_ORDER_NO_RETRIES = 3;

    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingPromoUsageMapper promoUsageMapper;
    private final BillingOrderMapper orderMapper;
    private final BillingRefundMapper refundMapper;
    private final BillingProperties properties;
    private final TenantMembershipPort tenantMembership;
    private final TenantActivityPort tenantActivityPort;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    @Autowired
    public BillingSubscriptionTxService(BillingSubscriptionMapper subscriptionMapper,
                                        BillingPromoUsageMapper promoUsageMapper,
                                        BillingOrderMapper orderMapper,
                                        BillingRefundMapper refundMapper,
                                        BillingProperties properties,
                                        TenantMembershipPort tenantMembership,
                                        TenantActivityPort tenantActivityPort,
                                        MeterRegistry meterRegistry) {
        this(subscriptionMapper, promoUsageMapper, orderMapper, refundMapper, properties,
                tenantMembership, tenantActivityPort, meterRegistry, Clock.system(SHANGHAI));
    }

    /** 支持固定时钟的单测构造器。 */
    public BillingSubscriptionTxService(BillingSubscriptionMapper subscriptionMapper,
                                        BillingPromoUsageMapper promoUsageMapper,
                                        BillingOrderMapper orderMapper,
                                        BillingRefundMapper refundMapper,
                                        BillingProperties properties,
                                        TenantMembershipPort tenantMembership,
                                        TenantActivityPort tenantActivityPort,
                                        MeterRegistry meterRegistry,
                                        Clock clock) {
        this.subscriptionMapper = subscriptionMapper;
        this.promoUsageMapper = promoUsageMapper;
        this.orderMapper = orderMapper;
        this.refundMapper = refundMapper;
        this.properties = properties;
        this.tenantMembership = tenantMembership;
        this.tenantActivityPort = tenantActivityPort;
        this.meterRegistry = meterRegistry;
        this.clock = clock == null ? Clock.system(SHANGHAI) : clock;
    }

    /** 回写 PENDING_SIGN 订阅的渠道客户 ID 与对账时间。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void recordPendingCheckoutTx(String subscriptionNo,
                                        Long expectedVersion,
                                        String providerCustomerId,
                                        LocalDateTime nextRetryAt) {
        if (subscriptionNo == null || expectedVersion == null) {
            return;
        }
        subscriptionMapper.casRecordPendingCheckout(
                subscriptionNo, expectedVersion, blankToNull(providerCustomerId), nextRetryAt);
    }

    /** 将 PENDING_SIGN 订阅置为 SIGN_FAILED（若已绑渠道协议则挂起立即远程解约）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public List<String> markSignFailedIfPendingTx(String subscriptionNo,
                                                  BillingSubscriptionCancelSource cancelSource) {
        if (subscriptionNo == null || subscriptionNo.isBlank()) {
            return List.of();
        }
        BillingSubscriptionDO sub = lockSubscriptionByNo(subscriptionNo.trim());
        if (sub == null || !BillingSubscriptionStatus.PENDING_SIGN.name().equals(sub.getStatus())) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        boolean hasProviderAgreement = hasText(sub.getProviderSubscriptionId());
        int updated = subscriptionMapper.casTransitionToStopped(
                sub.getSubscriptionNo(),
                BillingSubscriptionStatus.PENDING_SIGN.name(),
                sub.getVersion(),
                BillingSubscriptionStatus.SIGN_FAILED.name(),
                sub.getProviderSubscriptionId(),
                cancelSource.name(),
                now,
                hasProviderAgreement ? 1 : 0,
                hasProviderAgreement ? BillingRemoteUnbindMode.IMMEDIATE.name() : null,
                hasProviderAgreement ? now : null);
        if (updated == 1) {
            recordLifecycleMetric(sub.getProvider(), "sign_failed");
            return hasProviderAgreement ? List.of(sub.getSubscriptionNo()) : List.of();
        }
        return List.of();
    }

    /**
     * 周期自动续费单在 TX2 命中永久履约冲突（如租户已停用/降级/已升级）后的止损终止（B-06）：
     * 立即停止订阅并挂起 {@code IMMEDIATE} 远程解约，彻底阻断次月继续扣款-退款循环。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public List<String> terminateCycleOnPermanentConflictTx(String subscriptionNo,
                                                            BillingSubscriptionCancelSource cancelSource) {
        if (!hasText(subscriptionNo)) {
            return List.of();
        }
        BillingSubscriptionDO sub = lockSubscriptionByNo(subscriptionNo.trim());
        if (sub == null) {
            return List.of();
        }
        BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());
        if (status != BillingSubscriptionStatus.ACTIVE && status != BillingSubscriptionStatus.PAST_DUE) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        boolean hasRemote = hasText(sub.getProviderSubscriptionId());
        BillingSubscriptionCancelSource effectiveSource = cancelSource == null
                ? BillingSubscriptionCancelSource.PLAN_EXPIRED_DOWNGRADED : cancelSource;
        int updated = subscriptionMapper.casTransitionToStopped(
                sub.getSubscriptionNo(),
                status.name(),
                sub.getVersion(),
                BillingSubscriptionStatus.EXPIRED.name(),
                sub.getProviderSubscriptionId(),
                effectiveSource.name(),
                now,
                hasRemote ? 1 : 0,
                hasRemote ? BillingRemoteUnbindMode.IMMEDIATE.name() : null,
                hasRemote ? now : null);
        if (updated == 1) {
            recordLifecycleMetric(sub.getProvider(), "cycle_conflict_stopped");
            recordSubscriptionActivity(sub, TenantActivityType.TENANT_AUTO_RENEW_DISABLED,
                    "sub-conflict-stop-" + sub.getSubscriptionNo(), effectiveSource.name(), null, null);
            return hasRemote ? List.of(sub.getSubscriptionNo()) : List.of();
        }
        throw new ServerException("永久履约冲突终止订阅并发冲突", BillingErrorCodeEnum.BILLING_SYNC_FAILED);
    }

    /**
     * 支付宝 {@code dut_user_sign} 签约回调落库：加行锁并仅在 {@code provider_subscription_id} 由空首次绑定成功时放行首扣（B-07）；
     * 若首单已关/过期或订阅已终态（僵尸协议），自动挂起立即远程解约。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public AlipaySignBindResult bindAlipayAgreementOnSignTx(String subscriptionNo,
                                                            String providerSubscriptionId,
                                                            String providerCustomerId) {
        BillingSubscriptionDO sub = locateAndLockSubscription(
                PaymentProviderType.ALIPAY, subscriptionNo, providerSubscriptionId);
        if (sub == null) {
            return AlipaySignBindResult.ignored();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());
        if (status == BillingSubscriptionStatus.ACTIVE || status == BillingSubscriptionStatus.PAST_DUE) {
            return AlipaySignBindResult.alreadyActive(sub);
        }
        if (status != BillingSubscriptionStatus.PENDING_SIGN) {
            // 终态订阅收到迟到签约回调：落盘渠道协议 ID 并立即挂起解约，彻底封杀僵尸免密协议。
            if (hasText(providerSubscriptionId)) {
                subscriptionMapper.casEnqueueRemoteUnbind(
                        sub.getSubscriptionNo(), sub.getVersion(), providerSubscriptionId.trim(), now);
                return AlipaySignBindResult.needsImmediateUnbind(sub.getSubscriptionNo());
            }
            return AlipaySignBindResult.ignored();
        }

        // B-07 并发互斥门闩：若协议 ID 已由并发 dut_user_sign 或对账任务绑定过，严禁再次发起重复首扣。
        if (hasText(sub.getProviderSubscriptionId())) {
            return AlipaySignBindResult.alreadyBoundInFlight(sub);
        }

        BillingOrderDO initialOrder = orderMapper.selectByOrderNo(sub.getInitialOrderNo());
        boolean orderOpen = initialOrder != null
                && (BillingOrderStatus.PENDING.name().equals(initialOrder.getStatus())
                || BillingOrderStatus.INIT.name().equals(initialOrder.getStatus()))
                && (initialOrder.getExpiresAt() == null || initialOrder.getExpiresAt().isAfter(now));
        boolean subscriberStillAdmin = isActiveAdmin(sub.getTenantId(), sub.getSubscriberUserId());
        boolean tenantStillActive = tenantMembership.findTenant(sub.getTenantId(), true).isPresent();

        if (!orderOpen || !subscriberStillAdmin || !tenantStillActive) {
            BillingSubscriptionCancelSource source = !subscriberStillAdmin
                    ? BillingSubscriptionCancelSource.SUBSCRIBER_LEFT
                    : (!tenantStillActive ? BillingSubscriptionCancelSource.TENANT_CLOSED
                    : BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED);
            subscriptionMapper.casTransitionToStopped(
                    sub.getSubscriptionNo(),
                    BillingSubscriptionStatus.PENDING_SIGN.name(),
                    sub.getVersion(),
                    BillingSubscriptionStatus.SIGN_FAILED.name(),
                    blankToNull(providerSubscriptionId),
                    source.name(),
                    now,
                    hasText(providerSubscriptionId) ? 1 : 0,
                    hasText(providerSubscriptionId) ? BillingRemoteUnbindMode.IMMEDIATE.name() : null,
                    hasText(providerSubscriptionId) ? now : null);
            recordLifecycleMetric(sub.getProvider(), "late_sign_rejected");
            return hasText(providerSubscriptionId)
                    ? AlipaySignBindResult.needsImmediateUnbind(sub.getSubscriptionNo())
                    : AlipaySignBindResult.ignored();
        }

        int bound = subscriptionMapper.casBindProviderAgreementFirstTime(
                sub.getSubscriptionNo(), sub.getVersion(),
                blankToNull(providerSubscriptionId), blankToNull(providerCustomerId));
        if (bound != 1) {
            return AlipaySignBindResult.alreadyBoundInFlight(sub);
        }
        BillingSubscriptionDO refreshed = subscriptionMapper.selectBySubscriptionNo(sub.getSubscriptionNo());
        return AlipaySignBindResult.readyForInitialCharge(refreshed == null ? sub : refreshed, initialOrder);
    }

    /**
     * 订单进入 {@code FULFILLED} 后的同事务订阅收口钩子（TX3 阶段，绝不锁 {@code t_tenant}）：
     * 1）核销首月 88 折资格；2）首单激活或周期顺延；3）升级/宽限期手工续费替换旧订阅并挂起远程解约。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public List<String> onOrderFulfilledTx(BillingOrderDO fulfilledOrder,
                                           TenantPlanFulfillmentResult fulfillResult,
                                           String providerSubscriptionId,
                                           String providerCustomerId,
                                           LocalDateTime periodStart,
                                           LocalDateTime periodEnd) {
        if (fulfilledOrder == null) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        BillingOrderSource source = BillingOrderSource.fromCodeOrManual(fulfilledOrder.getOrderSource());
        List<String> subsToUnbind = new ArrayList<>();

        if (source == BillingOrderSource.AUTO_RENEW_INITIAL) {
            consumePromoUsageIfDiscounted(fulfilledOrder, now);
            BillingSubscriptionDO sub = hasText(fulfilledOrder.getSubscriptionNo())
                    ? lockSubscriptionByNo(fulfilledOrder.getSubscriptionNo())
                    : lockSubscriptionByInitialOrderNo(fulfilledOrder.getOrderNo());
            if (sub == null) {
                return subsToUnbind;
            }
            BillingSubscriptionStatus subStatus = BillingSubscriptionStatus.fromCode(sub.getStatus());
            if (subStatus != BillingSubscriptionStatus.PENDING_SIGN) {
                // B-03 防逃逸僵尸订阅：若首单已在离职/注销冻结 PENDING_SIGN 后成交，必须绑定渠道订阅 ID 并排队立即解约。
                if (subStatus != BillingSubscriptionStatus.ACTIVE && subStatus != BillingSubscriptionStatus.PAST_DUE) {
                    String escapedSubId = hasText(providerSubscriptionId)
                            ? providerSubscriptionId.trim() : blankToNull(sub.getProviderSubscriptionId());
                    if (escapedSubId != null) {
                        subscriptionMapper.casEnqueueRemoteUnbind(
                                sub.getSubscriptionNo(), sub.getVersion(), escapedSubId, now);
                        subsToUnbind.add(sub.getSubscriptionNo());
                    }
                }
                return subsToUnbind;
            }

            String resolvedSubId = hasText(providerSubscriptionId)
                    ? providerSubscriptionId.trim() : blankToNull(sub.getProviderSubscriptionId());
            String resolvedCustomerId = hasText(providerCustomerId)
                    ? providerCustomerId.trim() : blankToNull(sub.getProviderCustomerId());

            // 激活前实时复核签约人是否仍为有效管理员（防止支付途中离职/降权/注销留下带扣协议）。
            if (!isActiveAdmin(sub.getTenantId(), sub.getSubscriberUserId())) {
                boolean needRemote = resolvedSubId != null;
                int stopped = subscriptionMapper.casTransitionToStopped(
                        sub.getSubscriptionNo(),
                        BillingSubscriptionStatus.PENDING_SIGN.name(),
                        sub.getVersion(),
                        BillingSubscriptionStatus.CANCELED_AT_PERIOD_END.name(),
                        resolvedSubId,
                        BillingSubscriptionCancelSource.SUBSCRIBER_INELIGIBLE_AT_ACTIVATION.name(),
                        now,
                        needRemote ? 1 : 0,
                        needRemote ? BillingRemoteUnbindMode.IMMEDIATE.name() : null,
                        needRemote ? now : null);
                if (stopped != 1) {
                    throw new ServerException("订阅激活拒绝状态更新并发冲突", BillingErrorCodeEnum.BILLING_SYNC_FAILED);
                }
                if (needRemote) {
                    subsToUnbind.add(sub.getSubscriptionNo());
                }
                recordLifecycleMetric(sub.getProvider(), "activate_blocked_subscriber_revoked");
                return subsToUnbind;
            }

            PaymentProviderType provider = PaymentProviderType.fromCode(sub.getProvider());
            // B-02 硬不变量：严禁将缺失 provider_subscription_id 的 Stripe 订阅激活为 ACTIVE（否则永无法远程取消）。
            if (provider == PaymentProviderType.STRIPE && resolvedSubId == null) {
                throw new ServerException("Stripe 订阅激活缺失渠道订阅 ID，待补偿补齐后重试",
                        BillingErrorCodeEnum.BILLING_SYNC_FAILED);
            }

            // 升级开新自动续费前，先将同租户其他旧活订阅加锁置为 REPLACED 释放 uk_active_tenant 并挂起远程解约。
            replaceOtherActiveSubscriptions(
                    sub.getTenantId(), sub.getSubscriptionNo(),
                    BillingSubscriptionCancelSource.PLAN_UPGRADED, now, subsToUnbind);

            LocalDateTime effectivePeriodStart = periodStart != null ? periodStart : now;
            LocalDateTime effectivePeriodEnd;
            LocalDateTime nextBillingAt;
            LocalDateTime nextRetryAt;
            Integer updatedAnchorDay = null;
            if (provider == PaymentProviderType.ALIPAY) {
                // B-13：首期基准日固定取签约单落库日期，与 createSubscriptionCheckout 的 execute_time 严格一致，防跨午夜错位。
                LocalDate signDate = sub.getCreateTime() != null
                        ? sub.getCreateTime().toLocalDate()
                        : (fulfilledOrder.getCreateTime() != null
                        ? fulfilledOrder.getCreateTime().toLocalDate() : now.toLocalDate());
                nextBillingAt = BillingSubscriptionSchedulePolicy.resolveAlipayNextBillingAfterInitial(signDate);
                effectivePeriodEnd = BillingSubscriptionSchedulePolicy.resolveAlipayAuthoritativeExpireAt(
                        fulfillResult == null ? null : fulfillResult.planExpireAt(), nextBillingAt);
                nextRetryAt = nextBillingAt;
            } else {
                effectivePeriodEnd = periodEnd != null ? periodEnd
                        : (fulfillResult != null && fulfillResult.planExpireAt() != null
                        ? fulfillResult.planExpireAt() : now.plusMonths(1));
                nextBillingAt = effectivePeriodEnd;
                nextRetryAt = null;
                if (periodStart != null) {
                    updatedAnchorDay = periodStart.getDayOfMonth();
                }
            }
            BillingSubscriptionSchedulePolicy.NoticeSchedule notice =
                    BillingSubscriptionSchedulePolicy.computeInitialNoticeSchedule(nextBillingAt, now);

            int activated = subscriptionMapper.casActivate(
                    sub.getSubscriptionNo(),
                    sub.getVersion(),
                    resolvedSubId,
                    resolvedCustomerId,
                    updatedAnchorDay,
                    effectivePeriodStart,
                    effectivePeriodEnd,
                    nextBillingAt,
                    notice.stage(),
                    notice.triggerAt(),
                    nextRetryAt);
            if (activated != 1) {
                throw new ServerException("订阅激活 CAS 失败，触发事务回滚重试", BillingErrorCodeEnum.BILLING_SYNC_FAILED);
            }
            recordLifecycleMetric(sub.getProvider(), "activated");
            recordSubscriptionActivity(sub, TenantActivityType.TENANT_AUTO_RENEW_ENABLED,
                    "sub-enabled-" + sub.getSubscriptionNo(), null, effectivePeriodEnd, null);
            return subsToUnbind;
        }

        if (source == BillingOrderSource.AUTO_RENEW_CYCLE) {
            BillingSubscriptionDO sub = hasText(fulfilledOrder.getSubscriptionNo())
                    ? lockSubscriptionByNo(fulfilledOrder.getSubscriptionNo())
                    : null;
            if (sub == null) {
                return subsToUnbind;
            }
            BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());
            if (status != BillingSubscriptionStatus.ACTIVE && status != BillingSubscriptionStatus.PAST_DUE) {
                return subsToUnbind;
            }
            int orderCycle = fulfilledOrder.getCycleSeq() == null
                    ? (sub.getCycleSeq() == null ? 2 : sub.getCycleSeq() + 1) : fulfilledOrder.getCycleSeq();
            int currentCycle = sub.getCycleSeq() == null ? 1 : sub.getCycleSeq();
            // I-11：无论当前是 ACTIVE 还是 PAST_DUE，严禁旧周期订单重放无付款恢复状态。
            if (orderCycle <= currentCycle) {
                return subsToUnbind;
            }
            int nextCycleSeq = Math.max(currentCycle + 1, orderCycle);
            PaymentProviderType provider = PaymentProviderType.fromCode(sub.getProvider());
            LocalDateTime effectiveStart = periodStart != null ? periodStart : now;
            LocalDateTime effectiveEnd;
            LocalDateTime nextBillingAt;
            LocalDateTime nextRetryAt;
            if (provider == PaymentProviderType.ALIPAY) {
                // B-13：第 2+ 期下期账单日以原 nextBillingAt 为基准推进（而非 currentPeriodEnd），防止提前续费跨月跳月白送 1 个月。
                LocalDateTime anchorBase = sub.getNextBillingAt() != null
                        ? sub.getNextBillingAt()
                        : (sub.getCurrentPeriodEnd() != null ? sub.getCurrentPeriodEnd() : now);
                int anchorDay = sub.getBillingAnchorDay() == null ? 1 : sub.getBillingAnchorDay();
                nextBillingAt = BillingSubscriptionSchedulePolicy.resolveAlipayNextBillingAfterCycle(
                        anchorBase, anchorDay);
                if (!nextBillingAt.isAfter(now)) {
                    nextBillingAt = BillingSubscriptionSchedulePolicy.resolveAlipayNextBillingAfterCycle(
                            now, anchorDay);
                }
                effectiveEnd = BillingSubscriptionSchedulePolicy.resolveAlipayAuthoritativeExpireAt(
                        fulfillResult == null ? null : fulfillResult.planExpireAt(), nextBillingAt);
                nextRetryAt = nextBillingAt;
            } else {
                effectiveEnd = periodEnd != null ? periodEnd
                        : (fulfillResult != null && fulfillResult.planExpireAt() != null
                        ? fulfillResult.planExpireAt() : now.plusMonths(1));
                nextBillingAt = effectiveEnd;
                nextRetryAt = null;
            }
            BillingSubscriptionSchedulePolicy.NoticeSchedule notice =
                    BillingSubscriptionSchedulePolicy.computeInitialNoticeSchedule(nextBillingAt, now);

            int advanced = subscriptionMapper.casAdvanceCycle(
                    sub.getSubscriptionNo(),
                    status.name(),
                    sub.getVersion(),
                    nextCycleSeq,
                    effectiveStart,
                    effectiveEnd,
                    nextBillingAt,
                    notice.stage(),
                    notice.triggerAt(),
                    nextRetryAt);
            if (advanced != 1) {
                throw new ServerException("订阅周期推进 CAS 失败，触发事务回滚重试", BillingErrorCodeEnum.BILLING_SYNC_FAILED);
            }
            recordLifecycleMetric(sub.getProvider(), "cycle_renewed");
            return subsToUnbind;
        }

        // MANUAL 订单履约完成：UPGRADE 替换低档/旧自动续费；RENEW 替换 PAST_DUE 故障自动续费。
        if (BillingOrderType.UPGRADE.name().equals(fulfilledOrder.getOrderType())) {
            replaceOtherActiveSubscriptions(
                    fulfilledOrder.getTenantId(), null,
                    BillingSubscriptionCancelSource.PLAN_UPGRADED, now, subsToUnbind);
        } else if (BillingOrderType.RENEW.name().equals(fulfilledOrder.getOrderType())) {
            BillingSubscriptionDO active = subscriptionMapper.selectActiveByTenant(fulfilledOrder.getTenantId());
            if (active != null && BillingSubscriptionStatus.PAST_DUE.name().equals(active.getStatus())) {
                BillingSubscriptionDO lockedActive = lockSubscriptionByNo(active.getSubscriptionNo());
                if (lockedActive != null && BillingSubscriptionStatus.PAST_DUE.name().equals(lockedActive.getStatus())) {
                    replaceSingleSubscription(lockedActive, BillingSubscriptionCancelSource.MANUAL_RENEW_REPLACED,
                            now, subsToUnbind);
                }
            }
        }
        return subsToUnbind;
    }

    /**
     * Stripe 周期扣款成功（{@code invoice.paid(subscription_cycle)} 或主动重试成功）：
     * 按 {@code uk_provider_invoice} 幂等落库直入 {@code PAID} 的 {@code AUTO_RENEW_CYCLE} 订单。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public StripeCycleOrderResult recordStripeCyclePaidOrderTx(String subscriptionNo,
                                                               String providerSubscriptionId,
                                                               String providerInvoiceId,
                                                               String providerTradeNo,
                                                               Long paidAmountMinor,
                                                               String paidCurrency,
                                                               LocalDateTime paidAt) {
        if (!hasText(providerInvoiceId)) {
            return StripeCycleOrderResult.ignored("MISSING_INVOICE_ID");
        }
        BillingOrderDO existingByInvoice = orderMapper.selectByProviderAndInvoiceId(
                PaymentProviderType.STRIPE.name(), providerInvoiceId.trim());
        if (existingByInvoice != null) {
            if (BillingOrderStatus.FULFILLED.name().equals(existingByInvoice.getStatus())) {
                return StripeCycleOrderResult.alreadyFulfilled(existingByInvoice);
            }
            if (BillingOrderStatus.PAID.name().equals(existingByInvoice.getStatus())) {
                return StripeCycleOrderResult.readyForFulfillment(existingByInvoice);
            }
            return StripeCycleOrderResult.ignored("EXISTING_NON_PAID_STATE");
        }

        BillingSubscriptionDO sub = locateAndLockSubscription(
                PaymentProviderType.STRIPE, subscriptionNo, providerSubscriptionId);
        if (sub == null) {
            return StripeCycleOrderResult.ignored("SUBSCRIPTION_NOT_FOUND");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        String trimmedInvoiceId = providerInvoiceId.trim();
        // B-04：clientRequestId 强绑定不可变 providerInvoiceId，严禁与 cycleSeq 混用导致不同发票撞键吞单。
        String clientReqId = "cyc-st-" + trimmedInvoiceId;
        int nextCycleSeq = (sub.getCycleSeq() == null ? 1 : sub.getCycleSeq()) + 1;
        long expectedPlanVersion = tenantMembership.findTenant(sub.getTenantId(), false)
                .map(TenantAccessPort.TenantSnapshot::planVersion)
                .orElse(0L);
        long expectedAmount = sub.getRecurringAmountMinor();
        BillingSubscriptionStatus subStatus = BillingSubscriptionStatus.fromCode(sub.getStatus());

        if (subStatus != BillingSubscriptionStatus.ACTIVE && subStatus != BillingSubscriptionStatus.PAST_DUE) {
            // B-03：已停用订阅收到迟到扣款，必须同时落库退款订单与退款任务并优先用入参 providerSubscriptionId 排队立即解约，严禁静默吞钱。
            String resolvedSubId = hasText(providerSubscriptionId)
                    ? providerSubscriptionId.trim() : blankToNull(sub.getProviderSubscriptionId());
            if (resolvedSubId != null) {
                subscriptionMapper.casEnqueueRemoteUnbind(
                        sub.getSubscriptionNo(), sub.getVersion(), resolvedSubId, now);
            }
            String effectiveTradeNo = blankToNull(providerTradeNo);
            boolean hasValidMoney = effectiveTradeNo != null && paidAmountMinor != null && paidAmountMinor > 0L;
            boolean canAutoRefund = properties.getAutoRefund().isEnabled() && hasValidMoney;
            String targetStatus = canAutoRefund
                    ? BillingOrderStatus.REFUNDING.name() : BillingOrderStatus.REFUND_REQUIRED.name();
            Long refundId = null;
            BillingOrderDO stoppedOrder = insertStripeCycleOrder(
                    sub, nextCycleSeq, expectedPlanVersion, expectedAmount, trimmedInvoiceId, clientReqId,
                    effectiveTradeNo, paidAmountMinor, targetStatus, "SUBSCRIPTION_STOPPED_LATE_CYCLE", paidAt, now, false);
            if (stoppedOrder != null && hasValidMoney) {
                BillingRefundDO refund = enqueueRefundForCycleOrder(
                        stoppedOrder, effectiveTradeNo, paidAmountMinor,
                        "SUBSCRIPTION_STOPPED_LATE_CYCLE", canAutoRefund, now);
                refundId = refund == null ? null : refund.getId();
            }
            log.error("stripe_cycle_paid_on_stopped_subscription subNo={} status={} invoiceId={} tradeNo={} amount={} refundId={}",
                    sub.getSubscriptionNo(), sub.getStatus(), trimmedInvoiceId, effectiveTradeNo, paidAmountMinor, refundId);
            return StripeCycleOrderResult.stoppedNeedsUnbind(
                    stoppedOrder, refundId, resolvedSubId != null ? sub.getSubscriptionNo() : null);
        }

        boolean moneyValid = paidAmountMinor != null && paidAmountMinor.equals(expectedAmount)
                && paidCurrency != null && sub.getCurrency().equalsIgnoreCase(paidCurrency.trim());
        String effectiveTradeNo = blankToNull(providerTradeNo);
        for (int attempt = 0; attempt < MAX_ORDER_NO_RETRIES; attempt++) {
            BillingOrderDO order = buildStripeCycleOrder(
                    sub, nextCycleSeq, expectedPlanVersion, expectedAmount, trimmedInvoiceId, clientReqId,
                    effectiveTradeNo, paidAmountMinor,
                    moneyValid ? BillingOrderStatus.PAID.name() : BillingOrderStatus.REFUND_REQUIRED.name(),
                    moneyValid ? null : "AMOUNT_OR_CURRENCY_MISMATCH", paidAt, now, moneyValid);
            try {
                orderMapper.insert(order);
                if (!moneyValid) {
                    enqueueRefundForCycleOrder(order, effectiveTradeNo, paidAmountMinor,
                            "AMOUNT_OR_CURRENCY_MISMATCH", false, now);
                    return StripeCycleOrderResult.ignored("AMOUNT_OR_CURRENCY_MISMATCH");
                }
                return StripeCycleOrderResult.readyForFulfillment(order);
            } catch (DuplicateKeyException ex) {
                BillingOrderDO concurrentByInvoice = orderMapper.selectByProviderAndInvoiceId(
                        PaymentProviderType.STRIPE.name(), trimmedInvoiceId);
                if (concurrentByInvoice != null) {
                    if (BillingOrderStatus.FULFILLED.name().equals(concurrentByInvoice.getStatus())) {
                        return StripeCycleOrderResult.alreadyFulfilled(concurrentByInvoice);
                    }
                    if (BillingOrderStatus.PAID.name().equals(concurrentByInvoice.getStatus())) {
                        return StripeCycleOrderResult.readyForFulfillment(concurrentByInvoice);
                    }
                    return StripeCycleOrderResult.ignored("CONCURRENT_INVOICE_STATE");
                }
                BillingOrderDO sameClient = orderMapper.selectByTenantAndClientRequestId(sub.getTenantId(), clientReqId);
                if (sameClient != null && Objects.equals(trimmedInvoiceId, sameClient.getProviderInvoiceId())) {
                    if (BillingOrderStatus.PAID.name().equals(sameClient.getStatus())) {
                        return StripeCycleOrderResult.readyForFulfillment(sameClient);
                    }
                    if (BillingOrderStatus.FULFILLED.name().equals(sameClient.getStatus())) {
                        return StripeCycleOrderResult.alreadyFulfilled(sameClient);
                    }
                    return StripeCycleOrderResult.ignored("CONCURRENT_CLIENT_STATE");
                }
                if (attempt == MAX_ORDER_NO_RETRIES - 1) {
                    log.error("stripe_cycle_order_duplicate_conflict subNo={} cycleSeq={} invoiceId={} tradeNo={}",
                            sub.getSubscriptionNo(), nextCycleSeq, trimmedInvoiceId, effectiveTradeNo, ex);
                    throw new ServerException("Stripe 周期订单入账冲突", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
                }
            }
        }
        return StripeCycleOrderResult.ignored("RETRY_EXHAUSTED");
    }

    private BillingOrderDO insertStripeCycleOrder(BillingSubscriptionDO sub,
                                                  int nextCycleSeq,
                                                  long expectedPlanVersion,
                                                  long expectedAmount,
                                                  String trimmedInvoiceId,
                                                  String clientReqId,
                                                  String effectiveTradeNo,
                                                  Long paidAmountMinor,
                                                  String status,
                                                  String failureCode,
                                                  LocalDateTime paidAt,
                                                  LocalDateTime now,
                                                  boolean schedulePaidRetry) {
        for (int attempt = 0; attempt < MAX_ORDER_NO_RETRIES; attempt++) {
            BillingOrderDO order = buildStripeCycleOrder(
                    sub, nextCycleSeq, expectedPlanVersion, expectedAmount, trimmedInvoiceId, clientReqId,
                    effectiveTradeNo, paidAmountMinor, status, failureCode, paidAt, now, schedulePaidRetry);
            try {
                orderMapper.insert(order);
                return order;
            } catch (DuplicateKeyException ex) {
                BillingOrderDO existing = orderMapper.selectByProviderAndInvoiceId(
                        PaymentProviderType.STRIPE.name(), trimmedInvoiceId);
                if (existing != null) {
                    return existing;
                }
            }
        }
        return orderMapper.selectByProviderAndInvoiceId(PaymentProviderType.STRIPE.name(), trimmedInvoiceId);
    }

    private BillingOrderDO buildStripeCycleOrder(BillingSubscriptionDO sub,
                                                 int nextCycleSeq,
                                                 long expectedPlanVersion,
                                                 long expectedAmount,
                                                 String trimmedInvoiceId,
                                                 String clientReqId,
                                                 String effectiveTradeNo,
                                                 Long paidAmountMinor,
                                                 String status,
                                                 String failureCode,
                                                 LocalDateTime paidAt,
                                                 LocalDateTime now,
                                                 boolean schedulePaidRetry) {
        BillingOrderDO order = new BillingOrderDO();
        order.setOrderNo(BillingOrderNoGenerator.nextOrderNo(clock));
        order.setTenantId(sub.getTenantId());
        order.setOperatorId(sub.getSubscriberUserId());
        order.setClientRequestId(clientReqId);
        order.setOrderType(BillingOrderType.RENEW.name());
        order.setOrderSource(BillingOrderSource.AUTO_RENEW_CYCLE.name());
        order.setSubscriptionNo(sub.getSubscriptionNo());
        order.setCycleSeq(nextCycleSeq);
        order.setFromPlanTier(sub.getPlanTier());
        order.setTargetPlanTier(sub.getPlanTier());
        order.setBillingCycle(BillingCycle.MONTHLY.name());
        order.setExpectedPlanVersion(expectedPlanVersion);
        order.setProvider(PaymentProviderType.STRIPE.name());
        order.setCurrency(sub.getCurrency());
        order.setAmountMinor(expectedAmount);
        order.setOriginalAmountMinor(expectedAmount);
        order.setPaidAmountMinor(paidAmountMinor);
        order.setStatus(status);
        order.setProviderSessionId(trimmedInvoiceId);
        order.setProviderTradeNo(effectiveTradeNo);
        order.setProviderInvoiceId(trimmedInvoiceId);
        order.setExpiresAt(now);
        order.setPaidAt(paidAt == null ? now : paidAt);
        order.setFailureCode(failureCode);
        order.setRetryCount(0);
        order.setNextRetryAt(schedulePaidRetry
                ? now.plusSeconds(Math.max(5L, properties.getCompensation().getPaidRetryGraceSeconds())) : null);
        order.setVersion(0L);
        order.setCreateTime(now);
        order.setUpdateTime(now);
        return order;
    }

    /**
     * 支付宝周期自动扣款前落库 {@code AUTO_RENEW_CYCLE} {@code INIT} 订单。
     * 若碰撞 {@code uk_active_tenant} 且冲突单为管理员手工单，返回 {@code CONFLICT_MANUAL_ACTIVE} 延后 5 分钟不记失败。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public AlipayCycleInitResult createAlipayCycleInitOrderTx(BillingSubscriptionDO sub,
                                                              int nextCycleSeq,
                                                              int attemptNo) {
        LocalDateTime now = LocalDateTime.now(clock);
        String clientReqId = "cyc-" + sub.getSubscriptionNo() + "-c" + nextCycleSeq + "-a" + attemptNo;
        BillingOrderDO existing = orderMapper.selectByTenantAndClientRequestId(sub.getTenantId(), clientReqId);
        if (existing != null) {
            return AlipayCycleInitResult.existing(existing);
        }
        long expectedPlanVersion = tenantMembership.findTenant(sub.getTenantId(), false)
                .map(TenantAccessPort.TenantSnapshot::planVersion)
                .orElse(0L);
        LocalDateTime expiresAt = now.plusMinutes(15);
        LocalDateTime initNextRetryAt = now.plusSeconds(
                Math.max(30L, properties.getCompensation().getInitUnknownGraceSeconds()));

        for (int attempt = 0; attempt < MAX_ORDER_NO_RETRIES; attempt++) {
            BillingOrderDO order = new BillingOrderDO();
            order.setOrderNo(BillingOrderNoGenerator.nextOrderNo(clock));
            order.setTenantId(sub.getTenantId());
            order.setOperatorId(sub.getSubscriberUserId());
            order.setClientRequestId(clientReqId);
            order.setOrderType(BillingOrderType.RENEW.name());
            order.setOrderSource(BillingOrderSource.AUTO_RENEW_CYCLE.name());
            order.setSubscriptionNo(sub.getSubscriptionNo());
            order.setCycleSeq(nextCycleSeq);
            order.setFromPlanTier(sub.getPlanTier());
            order.setTargetPlanTier(sub.getPlanTier());
            order.setBillingCycle(BillingCycle.MONTHLY.name());
            order.setExpectedPlanVersion(expectedPlanVersion);
            order.setProvider(PaymentProviderType.ALIPAY.name());
            order.setCurrency(sub.getCurrency());
            order.setAmountMinor(sub.getRecurringAmountMinor());
            order.setOriginalAmountMinor(sub.getRecurringAmountMinor());
            order.setStatus(BillingOrderStatus.INIT.name());
            order.setExpiresAt(expiresAt);
            order.setRetryCount(0);
            order.setNextRetryAt(initNextRetryAt);
            order.setVersion(0L);
            order.setCreateTime(now);
            order.setUpdateTime(now);
            try {
                orderMapper.insert(order);
                return AlipayCycleInitResult.created(order);
            } catch (DuplicateKeyException ex) {
                BillingOrderDO sameClient = orderMapper.selectByTenantAndClientRequestId(sub.getTenantId(), clientReqId);
                if (sameClient != null) {
                    return AlipayCycleInitResult.existing(sameClient);
                }
                BillingOrderDO active = orderMapper.selectActiveByTenant(sub.getTenantId());
                if (active != null) {
                    if (BillingOrderSource.MANUAL.name().equals(active.getOrderSource())
                            || BillingOrderSource.AUTO_RENEW_INITIAL.name().equals(active.getOrderSource())) {
                        // 与管理员在途手工单碰撞：绝不计失败、不进 PAST_DUE、不发预警，延后 5 分钟重扫。
                        subscriptionMapper.casRescheduleRetry(
                                sub.getSubscriptionNo(), sub.getStatus(), sub.getVersion(),
                                sub.getRenewalAttemptCount() == null ? 0 : sub.getRenewalAttemptCount(),
                                now.plusMinutes(5));
                        return AlipayCycleInitResult.conflictManualActive();
                    }
                    return AlipayCycleInitResult.inFlightCycleExists(active);
                }
                if (attempt == MAX_ORDER_NO_RETRIES - 1) {
                    throw new ServerException("创建支付宝自动续费周期订单号冲突", ex,
                            BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
                }
            }
        }
        return AlipayCycleInitResult.conflictManualActive();
    }

    /**
     * 记录扣款失败并推进宽限期与重试槽位：
     * Stripe Webhook 同发票重复失败严格幂等忽略；支付宝首败进 PAST_DUE、后续失败保持 PAST_DUE 并对齐 09:00/21:00。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public FailureTransitionResult recordPaymentFailureTx(PaymentProviderType provider,
                                                          String subscriptionNo,
                                                          String providerSubscriptionId,
                                                          String providerInvoiceId,
                                                          String failureCode,
                                                          String failureReason,
                                                          boolean fromStripeWebhook) {
        BillingSubscriptionDO sub = locateAndLockSubscription(provider, subscriptionNo, providerSubscriptionId);
        if (sub == null) {
            return FailureTransitionResult.noop();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());
        int graceHours = Math.max(1, properties.getAutoRenew().getGracePeriodHours());
        int retryHours = Math.max(1, properties.getAutoRenew().getRetryIntervalHours());
        int targetCycleSeq = (sub.getCycleSeq() == null ? 1 : sub.getCycleSeq()) + 1;

        if (status == BillingSubscriptionStatus.ACTIVE) {
            LocalDateTime graceUntil = now.plusHours(graceHours);
            LocalDateTime nextRetryAt = BillingSubscriptionSchedulePolicy.computeNextRetryAt(provider, now, retryHours);
            int updated = subscriptionMapper.casMarkPastDue(
                    sub.getSubscriptionNo(), sub.getVersion(), blankToNull(providerInvoiceId), graceUntil, nextRetryAt);
            if (updated == 1) {
                BillingSubscriptionDO refreshed = subscriptionMapper.selectBySubscriptionNo(sub.getSubscriptionNo());
                recordSubscriptionActivity(refreshed == null ? sub : refreshed,
                        TenantActivityType.TENANT_AUTO_RENEW_PAYMENT_FAILED,
                        "sub-payfail-" + sub.getSubscriptionNo() + "-c" + targetCycleSeq + "-a1",
                        failureCode, null, nextRetryAt);
                recordLifecycleMetric(sub.getProvider(), "entered_past_due");
                return new FailureTransitionResult(true, refreshed == null ? sub : refreshed,
                        targetCycleSeq, 1, graceUntil, true, false, false);
            }
            return FailureTransitionResult.noop();
        }

        if (status == BillingSubscriptionStatus.PAST_DUE) {
            if (fromStripeWebhook) {
                // I-03：Stripe 同发票重复回调或 Webhook 崩溃重试：绝不重置 72h 宽限期、绝不递增尝试次数；
                // 但若同发票一致，返回 replayIdempotentSync=true 以便重试幂等补齐 plan_grace_until 与 uk_notice_key 通知。
                if (hasText(providerInvoiceId)
                        && Objects.equals(providerInvoiceId.trim(), sub.getProviderLatestInvoiceId())) {
                    return new FailureTransitionResult(false, sub, targetCycleSeq, 1,
                            sub.getGraceUntil(), true, false, true);
                }
                return FailureTransitionResult.noop();
            }
            int currentAttempt = sub.getRenewalAttemptCount() == null ? 1 : sub.getRenewalAttemptCount();
            int nextAttempt = currentAttempt + 1;
            int maxAttempts = Math.max(1, properties.getAutoRenew().getMaxRetryAttempts());
            boolean exhausted = BillingSubscriptionSchedulePolicy.isGracePeriodExhausted(
                    nextAttempt, maxAttempts, sub.getGraceUntil(), now);
            LocalDateTime nextRetryAt = exhausted
                    ? now : BillingSubscriptionSchedulePolicy.computeNextRetryAt(provider, now, retryHours);
            int updated = subscriptionMapper.casClaimPastDueRetry(
                    sub.getSubscriptionNo(), sub.getVersion(), nextAttempt, nextRetryAt);
            if (updated == 1) {
                BillingSubscriptionDO refreshed = subscriptionMapper.selectBySubscriptionNo(sub.getSubscriptionNo());
                return new FailureTransitionResult(true, refreshed == null ? sub : refreshed,
                        targetCycleSeq, nextAttempt, sub.getGraceUntil(), false, exhausted, false);
            }
        }
        return FailureTransitionResult.noop();
    }

    /** Stripe PAST_DUE 12h 定时重试前 CAS 抢占尝试次数；若已耗尽宽限期则返回需先在途查发票。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public StripeRetryClaimResult claimStripePastDueRetryTx(BillingSubscriptionDO sub) {
        if (sub == null || !BillingSubscriptionStatus.PAST_DUE.name().equals(sub.getStatus())) {
            return StripeRetryClaimResult.skip();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        int currentAttempt = sub.getRenewalAttemptCount() == null ? 0 : sub.getRenewalAttemptCount();
        int maxAttempts = Math.max(1, properties.getAutoRenew().getMaxRetryAttempts());
        if (BillingSubscriptionSchedulePolicy.isGracePeriodExhausted(
                currentAttempt, maxAttempts, sub.getGraceUntil(), now)) {
            return StripeRetryClaimResult.exhaustedNeedVerify(sub);
        }
        int nextAttempt = currentAttempt + 1;
        int retryHours = Math.max(1, properties.getAutoRenew().getRetryIntervalHours());
        boolean willExhaustAfterThis = BillingSubscriptionSchedulePolicy.isGracePeriodExhausted(
                nextAttempt, maxAttempts, sub.getGraceUntil(), now);
        LocalDateTime nextRetryAt = willExhaustAfterThis
                ? now.plusMinutes(1)
                : BillingSubscriptionSchedulePolicy.computeNextRetryAt(PaymentProviderType.STRIPE, now, retryHours);
        int updated = subscriptionMapper.casClaimPastDueRetry(
                sub.getSubscriptionNo(), sub.getVersion(), nextAttempt, nextRetryAt);
        if (updated != 1) {
            return StripeRetryClaimResult.skip();
        }
        BillingSubscriptionDO refreshed = subscriptionMapper.selectBySubscriptionNo(sub.getSubscriptionNo());
        return StripeRetryClaimResult.claimed(refreshed == null ? sub : refreshed, nextAttempt, willExhaustAfterThis);
    }

    /** Stripe 重试遇 5xx/限流瞬时异常：回退尝试计数并在 5 分钟后先查发票核实，不消耗有效重试次数。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void rollbackStripeRetryOnTransientErrorTx(String subscriptionNo, int rollbackAttemptCount) {
        BillingSubscriptionDO latest = subscriptionMapper.selectBySubscriptionNo(subscriptionNo);
        if (latest == null || !BillingSubscriptionStatus.PAST_DUE.name().equals(latest.getStatus())) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        subscriptionMapper.casRescheduleRetry(
                latest.getSubscriptionNo(),
                BillingSubscriptionStatus.PAST_DUE.name(),
                latest.getVersion(),
                Math.max(0, rollbackAttemptCount),
                now.plusMinutes(5));
    }

    /** 宽限期耗尽且确认无在途/已付扣款后：PAST_DUE -> EXPIRED（保留 grace_until），挂起立即远程解约。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public boolean markGraceExhaustedExpiredTx(String subscriptionNo, BillingSubscriptionCancelSource cancelSource) {
        BillingSubscriptionDO sub = lockSubscriptionByNo(subscriptionNo);
        if (sub == null || !BillingSubscriptionStatus.PAST_DUE.name().equals(sub.getStatus())) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        boolean needRemote = hasText(sub.getProviderSubscriptionId());
        int updated = subscriptionMapper.casTransitionToStopped(
                sub.getSubscriptionNo(),
                BillingSubscriptionStatus.PAST_DUE.name(),
                sub.getVersion(),
                BillingSubscriptionStatus.EXPIRED.name(),
                sub.getProviderSubscriptionId(),
                cancelSource.name(),
                now,
                needRemote ? 1 : 0,
                needRemote ? BillingRemoteUnbindMode.IMMEDIATE.name() : null,
                needRemote ? now : null);
        if (updated == 1) {
            recordLifecycleMetric(sub.getProvider(), "grace_expired");
            recordSubscriptionActivity(sub, TenantActivityType.TENANT_AUTO_RENEW_DISABLED,
                    "sub-expired-" + sub.getSubscriptionNo(), cancelSource.name(), null, null);
            return true;
        }
        return false;
    }

    /** 平台管理员主动关闭自动续费订阅（严格租户隔离 + 行锁防 CAS 静默丢失 + PENDING_SIGN 引导走取消订单接口）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public CancelResult cancelByPlatformAdminTx(Long tenantId, String subscriptionNo) {
        BillingSubscriptionDO sub = lockSubscriptionByNoAndTenant(subscriptionNo, tenantId);
        if (sub == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_SUBSCRIPTION_NOT_FOUND);
        }
        BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());
        if (status == BillingSubscriptionStatus.PENDING_SIGN) {
            // B-03：PENDING_SIGN 必须通过取消首单接口同步关闭渠道 Checkout Session，禁止仅置 SIGN_FAILED 逃逸出僵尸订阅。
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_STATE_INVALID);
        }
        if (status == BillingSubscriptionStatus.CANCELED_AT_PERIOD_END
                || status == BillingSubscriptionStatus.REPLACED
                || status == BillingSubscriptionStatus.EXPIRED
                || status == BillingSubscriptionStatus.SIGN_FAILED) {
            return new CancelResult(sub, false, false, false);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        boolean wasPastDue = status == BillingSubscriptionStatus.PAST_DUE;
        boolean hasRemote = hasText(sub.getProviderSubscriptionId());
        BillingRemoteUnbindMode mode = null;
        if (hasRemote) {
            mode = (PaymentProviderType.STRIPE.name().equals(sub.getProvider())
                    && status == BillingSubscriptionStatus.ACTIVE)
                    ? BillingRemoteUnbindMode.AT_PERIOD_END
                    : BillingRemoteUnbindMode.IMMEDIATE;
        }

        int updated = subscriptionMapper.casTransitionToStopped(
                sub.getSubscriptionNo(),
                status.name(),
                sub.getVersion(),
                BillingSubscriptionStatus.CANCELED_AT_PERIOD_END.name(),
                sub.getProviderSubscriptionId(),
                BillingSubscriptionCancelSource.PLATFORM_ADMIN.name(),
                now,
                hasRemote ? 1 : 0,
                mode == null ? null : mode.name(),
                hasRemote ? now : null);
        if (updated != 1) {
            throw new ServerException("关闭自动续费并发冲突，请重试", BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
        BillingSubscriptionDO refreshed = subscriptionMapper.selectBySubscriptionNo(sub.getSubscriptionNo());
        recordLifecycleMetric(sub.getProvider(), "canceled_by_platform_admin");
        recordSubscriptionActivity(refreshed == null ? sub : refreshed,
                TenantActivityType.TENANT_AUTO_RENEW_DISABLED,
                "sub-cancel-admin-" + sub.getSubscriptionNo(),
                BillingSubscriptionCancelSource.PLATFORM_ADMIN.name(), null, null);
        return new CancelResult(refreshed == null ? sub : refreshed, true, hasRemote, wasPastDue);
    }

    /** 兼容 5 参调用（默认不判定为 Portal 撤销取消反制）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public ProviderSyncResult handleProviderSubscriptionSyncTx(PaymentProviderType provider,
                                                               String subscriptionNo,
                                                               String providerSubscriptionId,
                                                               boolean deletedOnProvider,
                                                               Boolean cancelAtPeriodEnd) {
        return handleProviderSubscriptionSyncTx(
                provider, subscriptionNo, providerSubscriptionId, deletedOnProvider, cancelAtPeriodEnd, null);
    }

    /**
     * 处理支付方回调（Stripe {@code subscription.updated}/{@code subscription.deleted}、支付宝 {@code dut_user_unsign}）：
     * 支持支付方自助解绑同步、远程解约确认收口以及经 {@code previous_attributes} 确认的 Portal 撤销取消防御反制（B-12）。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public ProviderSyncResult handleProviderSubscriptionSyncTx(PaymentProviderType provider,
                                                               String subscriptionNo,
                                                               String providerSubscriptionId,
                                                               boolean deletedOnProvider,
                                                               Boolean cancelAtPeriodEnd,
                                                               Boolean cancelAtPeriodEndReverted) {
        BillingSubscriptionDO sub = locateAndLockSubscription(provider, subscriptionNo, providerSubscriptionId);
        if (sub == null) {
            return ProviderSyncResult.noop();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());

        // B-12 乱序防护：仅当 previous_attributes 明确证明 cancel_at_period_end 从 true 翻回 false（或兼容传 null 且非待到期解约乱序），
        // 才反制强制 IMMEDIATE 取消，严禁把在途乱序的 subscription.updated(cancel_at_period_end=false) 误判为 Portal 恢复并删掉 AT_PERIOD_END 订阅。
        boolean confirmedReactivation = Boolean.TRUE.equals(cancelAtPeriodEndReverted);
        if (!deletedOnProvider && Boolean.FALSE.equals(cancelAtPeriodEnd) && confirmedReactivation
                && (status == BillingSubscriptionStatus.CANCELED_AT_PERIOD_END
                || status == BillingSubscriptionStatus.REPLACED
                || status == BillingSubscriptionStatus.EXPIRED
                || status == BillingSubscriptionStatus.SIGN_FAILED)) {
            log.warn("stripe_portal_reactivation_blocked subNo={} localStatus={} providerSubId={}",
                    sub.getSubscriptionNo(), sub.getStatus(), sub.getProviderSubscriptionId());
            subscriptionMapper.casEnqueueRemoteUnbind(
                    sub.getSubscriptionNo(), sub.getVersion(),
                    hasText(providerSubscriptionId) ? providerSubscriptionId.trim() : sub.getProviderSubscriptionId(),
                    now);
            recordLifecycleMetric(sub.getProvider(), "portal_reactivation_blocked");
            return ProviderSyncResult.forceImmediateUnbind(sub);
        }

        boolean providerStopped = deletedOnProvider || Boolean.TRUE.equals(cancelAtPeriodEnd);
        if (!providerStopped) {
            return ProviderSyncResult.noop();
        }

        if (status == BillingSubscriptionStatus.ACTIVE || status == BillingSubscriptionStatus.PAST_DUE) {
            boolean wasPastDue = status == BillingSubscriptionStatus.PAST_DUE;
            int updated = subscriptionMapper.casTransitionToStopped(
                    sub.getSubscriptionNo(),
                    status.name(),
                    sub.getVersion(),
                    BillingSubscriptionStatus.CANCELED_AT_PERIOD_END.name(),
                    hasText(providerSubscriptionId) ? providerSubscriptionId.trim() : sub.getProviderSubscriptionId(),
                    BillingSubscriptionCancelSource.PROVIDER_USER.name(),
                    now,
                    0,
                    null,
                    null);
            if (updated == 1) {
                BillingSubscriptionDO refreshed = subscriptionMapper.selectBySubscriptionNo(sub.getSubscriptionNo());
                recordLifecycleMetric(sub.getProvider(), "unbound_by_provider_user");
                recordSubscriptionActivity(refreshed == null ? sub : refreshed,
                        TenantActivityType.TENANT_AUTO_RENEW_DISABLED,
                        "sub-cancel-provider-" + sub.getSubscriptionNo(),
                        BillingSubscriptionCancelSource.PROVIDER_USER.name(), null, null);
                return ProviderSyncResult.unboundByProvider(refreshed == null ? sub : refreshed, wasPastDue);
            }
            return ProviderSyncResult.noop();
        }

        if (status == BillingSubscriptionStatus.PENDING_SIGN) {
            subscriptionMapper.casTransitionToStopped(
                    sub.getSubscriptionNo(),
                    status.name(),
                    sub.getVersion(),
                    BillingSubscriptionStatus.SIGN_FAILED.name(),
                    hasText(providerSubscriptionId) ? providerSubscriptionId.trim() : sub.getProviderSubscriptionId(),
                    BillingSubscriptionCancelSource.PROVIDER_USER.name(),
                    now,
                    0,
                    null,
                    null);
            return ProviderSyncResult.noop();
        }

        // 已处于本地终止态且收到渠道已删除或符合 AT_PERIOD_END 模式的确认：收敛 pending_remote_unbind=0。
        if (Integer.valueOf(1).equals(sub.getPendingRemoteUnbind())) {
            boolean modeSatisfied = deletedOnProvider
                    || (Boolean.TRUE.equals(cancelAtPeriodEnd)
                    && BillingRemoteUnbindMode.AT_PERIOD_END.name().equals(sub.getRemoteUnbindMode()));
            if (modeSatisfied) {
                subscriptionMapper.casMarkRemoteUnbound(sub.getSubscriptionNo(), sub.getVersion(), now);
            }
        }
        // I-03：Webhook 重试自愈：若已是 PROVIDER_USER 导致的 CANCELED_AT_PERIOD_END，返回幂等补发信号（通知有 uk_notice_key 防重）。
        if (status == BillingSubscriptionStatus.CANCELED_AT_PERIOD_END
                && BillingSubscriptionCancelSource.PROVIDER_USER.name().equals(sub.getCancelSource())) {
            return ProviderSyncResult.unboundByProvider(sub, sub.getGraceUntil() != null);
        }
        return ProviderSyncResult.noop();
    }

    /** 独立事务入口（供无事务编排器如 precheck 扣款前资格复核调用，确保 Outbox MANDATORY 事务上下文有效，I-02）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public List<FrozenSubscription> freezeSubscriptionsInNewTx(List<BillingSubscriptionDO> candidates,
                                                               BillingSubscriptionCancelSource cancelSource,
                                                               boolean replaceTargetStatus,
                                                               boolean recordActivity) {
        return freezeSubscriptionsInCurrentTx(candidates, cancelSource, replaceTargetStatus, recordActivity);
    }

    /**
     * 生命周期钩子事务内冻结订阅（严禁在账号注销 Phase 4 读写 {@code t_tenant}，是否写动态由调用方显式控制）。
     * B-10：逐行加锁读取最新 version 再执行 CAS，杜绝并发版本递增导致的静默 CAS=0 漏解绑。
     */
    public List<FrozenSubscription> freezeSubscriptionsInCurrentTx(List<BillingSubscriptionDO> candidates,
                                                                   BillingSubscriptionCancelSource cancelSource,
                                                                   boolean replaceTargetStatus,
                                                                   boolean recordActivity) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        List<FrozenSubscription> frozen = new ArrayList<>();
        for (BillingSubscriptionDO candidate : candidates) {
            if (candidate == null || !hasText(candidate.getSubscriptionNo())) {
                continue;
            }
            BillingSubscriptionDO locked = subscriptionMapper.selectBySubscriptionNoForUpdate(candidate.getSubscriptionNo());
            BillingSubscriptionDO sub = locked != null ? locked : candidate;
            BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());
            if (status == null || !status.isLifecycleManaged()) {
                continue;
            }
            BillingSubscriptionStatus targetStatus = status == BillingSubscriptionStatus.PENDING_SIGN
                    ? BillingSubscriptionStatus.SIGN_FAILED
                    : (replaceTargetStatus ? BillingSubscriptionStatus.REPLACED
                    : BillingSubscriptionStatus.CANCELED_AT_PERIOD_END);
            boolean hasRemote = hasText(sub.getProviderSubscriptionId());
            int updated = subscriptionMapper.casTransitionToStopped(
                    sub.getSubscriptionNo(),
                    status.name(),
                    sub.getVersion(),
                    targetStatus.name(),
                    sub.getProviderSubscriptionId(),
                    cancelSource.name(),
                    now,
                    hasRemote ? 1 : 0,
                    hasRemote ? BillingRemoteUnbindMode.IMMEDIATE.name() : null,
                    hasRemote ? now : null);
            if (updated != 1) {
                throw new ServerException("冻结订阅并发冲突，已回滚事务重试: " + sub.getSubscriptionNo(),
                        BillingErrorCodeEnum.BILLING_SYNC_FAILED);
            }
            recordLifecycleMetric(sub.getProvider(), "lifecycle_frozen_" + cancelSource.name());
            if (recordActivity) {
                recordSubscriptionActivity(sub, TenantActivityType.TENANT_AUTO_RENEW_DISABLED,
                        "sub-lifecycle-" + sub.getSubscriptionNo() + "-" + cancelSource.name(),
                        cancelSource.name(), null, null);
            }
            frozen.add(new FrozenSubscription(
                    sub, status == BillingSubscriptionStatus.PAST_DUE, hasRemote));
        }
        return frozen;
    }

    /** 推进或清空 ACTIVE 订阅的 T-7/T-3 提醒计划（防队头饥饿）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public boolean advanceNoticeScheduleTx(BillingSubscriptionDO sub, String nextStage, LocalDateTime nextNoticeAt) {
        if (sub == null) {
            return false;
        }
        return subscriptionMapper.casAdvanceNoticeSchedule(
                sub.getSubscriptionNo(), sub.getVersion(), nextStage, nextNoticeAt) == 1;
    }

    /** 标记渠道远程解绑确认完成。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void markRemoteUnboundTx(String subscriptionNo, Long expectedVersion) {
        subscriptionMapper.casMarkRemoteUnbound(subscriptionNo, expectedVersion, LocalDateTime.now(clock));
    }

    /** 远程解绑失败按指数退避排期重试。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public int scheduleRemoteUnbindRetryTx(String subscriptionNo, Long expectedVersion, int currentRetryCount) {
        int idx = Math.min(Math.max(0, currentRetryCount), UNBIND_RETRY_BACKOFF_SECONDS.length - 1);
        LocalDateTime nextRetryAt = LocalDateTime.now(clock).plusSeconds(UNBIND_RETRY_BACKOFF_SECONDS[idx]);
        subscriptionMapper.casScheduleRemoteUnbindRetry(subscriptionNo, expectedVersion, nextRetryAt);
        return currentRetryCount + 1;
    }

    /** 延后 PENDING_SIGN 订阅对账时间。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void reschedulePendingSignTx(BillingSubscriptionDO sub, LocalDateTime nextRetryAt) {
        if (sub == null) {
            return;
        }
        subscriptionMapper.casRescheduleRetry(
                sub.getSubscriptionNo(), BillingSubscriptionStatus.PENDING_SIGN.name(),
                sub.getVersion(), 0, nextRetryAt);
    }

    /** 延后在途或异常订阅的下次扫描时间，杜绝队头饥饿与 30s 活锁（B-13）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void rescheduleSubscriptionRetryTx(String subscriptionNo, LocalDateTime nextRetryAt) {
        if (!hasText(subscriptionNo) || nextRetryAt == null) {
            return;
        }
        BillingSubscriptionDO latest = subscriptionMapper.selectBySubscriptionNo(subscriptionNo.trim());
        if (latest == null) {
            return;
        }
        int attempts = latest.getRenewalAttemptCount() == null ? 0 : latest.getRenewalAttemptCount();
        subscriptionMapper.casRescheduleRetry(
                latest.getSubscriptionNo(), latest.getStatus(), latest.getVersion(), attempts, nextRetryAt);
    }

    /** 补写 PAST_DUE 订阅缺失的 Stripe 未付发票 ID（I-12）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void fillLatestInvoiceIdIfAbsentTx(String subscriptionNo, String latestInvoiceId) {
        if (!hasText(subscriptionNo) || !hasText(latestInvoiceId)) {
            return;
        }
        BillingSubscriptionDO latest = subscriptionMapper.selectBySubscriptionNo(subscriptionNo.trim());
        if (latest == null || !BillingSubscriptionStatus.PAST_DUE.name().equals(latest.getStatus())
                || hasText(latest.getProviderLatestInvoiceId())) {
            return;
        }
        subscriptionMapper.casFillLatestInvoiceIdIfAbsent(
                latest.getSubscriptionNo(), latest.getVersion(), latestInvoiceId.trim());
    }

    /**
     * B-05：付费租户降级回免费版后在持有 {@code t_tenant FOR UPDATE} 的同事务中彻底收口全部订阅：
     * 归档 {@code CANCELED_AT_PERIOD_END} 并加锁终止残留的 {@code ACTIVE}/{@code PAST_DUE}/{@code PENDING_SIGN}，
     * 释放 {@code uk_active_tenant} 并挂起 {@code IMMEDIATE} 远程解约，防止锁死免费版重开与月扣月退死循环。
     */
    public List<FrozenSubscription> terminateAllOnDowngradeInCurrentTx(Long tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        subscriptionMapper.markCanceledExpiredByTenant(tenantId);
        List<BillingSubscriptionDO> remaining = subscriptionMapper.selectLifecycleManagedByTenantForUpdate(tenantId);
        if (remaining == null || remaining.isEmpty()) {
            remaining = subscriptionMapper.selectLifecycleManagedByTenant(tenantId);
        }
        if (remaining == null || remaining.isEmpty()) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        List<FrozenSubscription> terminated = new ArrayList<>();
        for (BillingSubscriptionDO sub : remaining) {
            BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());
            if (status == null || !status.isLifecycleManaged()) {
                continue;
            }
            BillingSubscriptionStatus targetStatus = status == BillingSubscriptionStatus.PENDING_SIGN
                    ? BillingSubscriptionStatus.SIGN_FAILED : BillingSubscriptionStatus.EXPIRED;
            BillingSubscriptionCancelSource source = status == BillingSubscriptionStatus.PAST_DUE
                    ? BillingSubscriptionCancelSource.PAYMENT_RETRY_EXHAUSTED
                    : BillingSubscriptionCancelSource.PLAN_EXPIRED_DOWNGRADED;
            boolean hasRemote = hasText(sub.getProviderSubscriptionId());
            int updated = subscriptionMapper.casTransitionToStopped(
                    sub.getSubscriptionNo(),
                    status.name(),
                    sub.getVersion(),
                    targetStatus.name(),
                    sub.getProviderSubscriptionId(),
                    source.name(),
                    now,
                    hasRemote ? 1 : 0,
                    hasRemote ? BillingRemoteUnbindMode.IMMEDIATE.name() : null,
                    hasRemote ? now : null);
            if (updated != 1) {
                throw new ServerException("到期降级终止残留订阅并发冲突: " + sub.getSubscriptionNo(),
                        BillingErrorCodeEnum.BILLING_SYNC_FAILED);
            }
            recordLifecycleMetric(sub.getProvider(), "downgrade_terminated_" + source.name());
            terminated.add(new FrozenSubscription(sub, status == BillingSubscriptionStatus.PAST_DUE, hasRemote));
        }
        return terminated;
    }

    /** 兼容既有调用：委托 {@link #terminateAllOnDowngradeInCurrentTx(Long)} 归档并清理残留订阅。 */
    public void archiveCanceledOnDowngradeInCurrentTx(Long tenantId) {
        terminateAllOnDowngradeInCurrentTx(tenantId);
    }

    private void consumePromoUsageIfDiscounted(BillingOrderDO order, LocalDateTime now) {
        if (!BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88.equals(order.getDiscountCode())) {
            return;
        }
        long original = order.getOriginalAmountMinor() == null ? order.getAmountMinor() : order.getOriginalAmountMinor();
        long discount = original - order.getAmountMinor();
        if (discount <= 0L) {
            return;
        }
        BillingPromoUsageDO usage = new BillingPromoUsageDO();
        usage.setTenantId(order.getTenantId());
        usage.setPlanTier(order.getTargetPlanTier());
        usage.setPromoCode(BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88);
        usage.setOrderNo(order.getOrderNo());
        usage.setSubscriptionNo(order.getSubscriptionNo());
        usage.setDiscountMinor(discount);
        usage.setConsumedAt(now);
        usage.setCreateTime(now);
        try {
            promoUsageMapper.insert(usage);
        } catch (DuplicateKeyException ignored) {
            // 幂等重入保护（uk_tenant_tier_promo / uk_order_no）。
        }
    }

    private void replaceOtherActiveSubscriptions(Long tenantId,
                                                 String excludeSubscriptionNo,
                                                 BillingSubscriptionCancelSource cancelSource,
                                                 LocalDateTime now,
                                                 List<String> subsToUnbind) {
        List<BillingSubscriptionDO> managed = subscriptionMapper.selectLifecycleManagedByTenantForUpdate(tenantId);
        if (managed == null || managed.isEmpty()) {
            managed = subscriptionMapper.selectLifecycleManagedByTenant(tenantId);
        }
        if (managed == null || managed.isEmpty()) {
            return;
        }
        for (BillingSubscriptionDO item : managed) {
            if (excludeSubscriptionNo != null && excludeSubscriptionNo.equals(item.getSubscriptionNo())) {
                continue;
            }
            if (BillingSubscriptionStatus.ACTIVE.name().equals(item.getStatus())
                    || BillingSubscriptionStatus.PAST_DUE.name().equals(item.getStatus())) {
                replaceSingleSubscription(item, cancelSource, now, subsToUnbind);
            }
        }
    }

    private void replaceSingleSubscription(BillingSubscriptionDO sub,
                                           BillingSubscriptionCancelSource cancelSource,
                                           LocalDateTime now,
                                           List<String> subsToUnbind) {
        boolean hasRemote = hasText(sub.getProviderSubscriptionId());
        int updated = subscriptionMapper.casTransitionToStopped(
                sub.getSubscriptionNo(),
                sub.getStatus(),
                sub.getVersion(),
                BillingSubscriptionStatus.REPLACED.name(),
                sub.getProviderSubscriptionId(),
                cancelSource.name(),
                now,
                hasRemote ? 1 : 0,
                hasRemote ? BillingRemoteUnbindMode.IMMEDIATE.name() : null,
                hasRemote ? now : null);
        if (updated != 1) {
            throw new ServerException("替换旧订阅并发冲突，触发事务回滚重试: " + sub.getSubscriptionNo(),
                    BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
        recordLifecycleMetric(sub.getProvider(), "replaced_" + cancelSource.name());
        if (hasRemote) {
            subsToUnbind.add(sub.getSubscriptionNo());
        }
    }

    private BillingRefundDO enqueueRefundForCycleOrder(BillingOrderDO order,
                                                       String tradeNo,
                                                       Long paidAmountMinor,
                                                       String reasonCode,
                                                       boolean autoRefund,
                                                       LocalDateTime now) {
        if (!hasText(tradeNo) || paidAmountMinor == null || paidAmountMinor <= 0L) {
            return null;
        }
        BillingRefundDO existing = refundMapper.selectByProviderAndTradeNo(order.getProvider(), tradeNo);
        if (existing != null) {
            return existing;
        }
        BillingRefundDO refund = new BillingRefundDO();
        refund.setRefundNo(BillingRefundNoGenerator.nextRefundNo(clock));
        refund.setOrderNo(order.getOrderNo());
        refund.setTenantId(order.getTenantId());
        refund.setProvider(order.getProvider());
        refund.setTargetProviderTradeNo(tradeNo);
        refund.setCurrency(order.getCurrency());
        refund.setRefundAmountMinor(paidAmountMinor);
        refund.setReasonCode(reasonCode);
        refund.setStatus(autoRefund ? BillingRefundStatus.PENDING.name() : BillingRefundStatus.MANUAL_REQUIRED.name());
        refund.setFailureCode(autoRefund ? null : reasonCode);
        refund.setFailureMessage(autoRefund
                ? "已停用订阅收到迟到扣款，自动原路退款"
                : "自动续费周期单金额/币种核验异常或未开自动退，转人工审核退款");
        refund.setRetryCount(0);
        refund.setNextRetryAt(autoRefund ? now : null);
        refund.setVersion(0L);
        refund.setCreateTime(now);
        refund.setUpdateTime(now);
        try {
            refundMapper.insert(refund);
            return refund;
        } catch (DuplicateKeyException ignored) {
            return refundMapper.selectByProviderAndTradeNo(order.getProvider(), tradeNo);
        }
    }

    private BillingSubscriptionDO lockSubscriptionByNo(String subscriptionNo) {
        if (!hasText(subscriptionNo)) {
            return null;
        }
        BillingSubscriptionDO locked = subscriptionMapper.selectBySubscriptionNoForUpdate(subscriptionNo.trim());
        return locked != null ? locked : subscriptionMapper.selectBySubscriptionNo(subscriptionNo.trim());
    }

    private BillingSubscriptionDO lockSubscriptionByInitialOrderNo(String initialOrderNo) {
        if (!hasText(initialOrderNo)) {
            return null;
        }
        BillingSubscriptionDO sub = subscriptionMapper.selectByInitialOrderNo(initialOrderNo.trim());
        if (sub == null) {
            return null;
        }
        return lockSubscriptionByNo(sub.getSubscriptionNo());
    }

    private BillingSubscriptionDO lockSubscriptionByNoAndTenant(String subscriptionNo, Long tenantId) {
        if (!hasText(subscriptionNo) || tenantId == null) {
            return null;
        }
        BillingSubscriptionDO locked = subscriptionMapper.selectBySubscriptionNoAndTenantForUpdate(
                subscriptionNo.trim(), tenantId);
        return locked != null ? locked : subscriptionMapper.selectBySubscriptionNoAndTenant(subscriptionNo.trim(), tenantId);
    }

    private BillingSubscriptionDO locateAndLockSubscription(PaymentProviderType provider,
                                                            String subscriptionNo,
                                                            String providerSubscriptionId) {
        if (hasText(subscriptionNo)) {
            BillingSubscriptionDO byNo = lockSubscriptionByNo(subscriptionNo);
            if (byNo != null) {
                return byNo;
            }
        }
        if (provider != null && hasText(providerSubscriptionId)) {
            BillingSubscriptionDO byProvider = subscriptionMapper.selectByProviderSubscriptionId(
                    provider.name(), providerSubscriptionId.trim());
            if (byProvider != null) {
                return lockSubscriptionByNo(byProvider.getSubscriptionNo());
            }
        }
        return null;
    }

    private boolean isActiveAdmin(Long tenantId, Long userId) {
        if (tenantId == null || userId == null) {
            return false;
        }
        String role = tenantMembership.recipientRole(tenantId, userId);
        return role != null && ADMIN_ROLES.contains(role);
    }

    private void recordSubscriptionActivity(BillingSubscriptionDO sub,
                                            TenantActivityType type,
                                            String eventId,
                                            String reason,
                                            LocalDateTime planExpireAt,
                                            LocalDateTime retryAt) {
        String tenantName = tenantMembership.findTenant(sub.getTenantId(), false)
                .map(TenantAccessPort.TenantSnapshot::name)
                .orElse("团队租户");
        // I-02：键名严格对齐 TenantActivityType 白名单（plan / provider / subscriptionNo / planExpireAt / reason / retryAt）。
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("subscriptionNo", sub.getSubscriptionNo());
        details.put("provider", sub.getProvider());
        if (hasText(sub.getPlanTier())) {
            details.put("plan", sub.getPlanTier());
        }
        if (planExpireAt != null) {
            details.put("planExpireAt", planExpireAt.toString());
        }
        if (hasText(reason)) {
            details.put("reason", reason);
        }
        if (retryAt != null) {
            details.put("retryAt", retryAt.atZone(SHANGHAI).toOffsetDateTime().toString());
        }
        try {
            tenantActivityPort.recordSystemPlanActivity(sub.getTenantId(), eventId, type, tenantName, details);
        } catch (RuntimeException ex) {
            log.warn("billing_subscription_activity_record_failed subNo={} type={}",
                    sub.getSubscriptionNo(), type.name(), ex);
        }
    }

    private void recordLifecycleMetric(String provider, String outcome) {
        meterRegistry.counter("verse.billing.subscription.lifecycle.total",
                "provider", provider == null ? "UNKNOWN" : provider,
                "outcome", outcome).increment();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String blankToNull(String value) {
        return hasText(value) ? value.trim() : null;
    }

    /** 支付宝签约回调落库结果。 */
    public record AlipaySignBindResult(Outcome outcome,
                                       BillingSubscriptionDO subscription,
                                       BillingOrderDO initialOrder,
                                       String unbindSubscriptionNo) {
        public enum Outcome {
            READY_FOR_INITIAL_CHARGE, ALREADY_ACTIVE, ALREADY_BOUND_IN_FLIGHT, NEEDS_IMMEDIATE_UNBIND, IGNORED
        }

        public static AlipaySignBindResult readyForInitialCharge(BillingSubscriptionDO sub, BillingOrderDO order) {
            return new AlipaySignBindResult(Outcome.READY_FOR_INITIAL_CHARGE, sub, order, null);
        }

        public static AlipaySignBindResult alreadyActive(BillingSubscriptionDO sub) {
            return new AlipaySignBindResult(Outcome.ALREADY_ACTIVE, sub, null, null);
        }

        public static AlipaySignBindResult alreadyBoundInFlight(BillingSubscriptionDO sub) {
            return new AlipaySignBindResult(Outcome.ALREADY_BOUND_IN_FLIGHT, sub, null, null);
        }

        public static AlipaySignBindResult needsImmediateUnbind(String subNo) {
            return new AlipaySignBindResult(Outcome.NEEDS_IMMEDIATE_UNBIND, null, null, subNo);
        }

        public static AlipaySignBindResult ignored() {
            return new AlipaySignBindResult(Outcome.IGNORED, null, null, null);
        }
    }

    /** Stripe 周期付费落单结果。 */
    public record StripeCycleOrderResult(Outcome outcome, BillingOrderDO order,
                                         Long refundId, String unbindSubscriptionNo, String reason) {
        public enum Outcome {
            READY_FOR_FULFILLMENT, ALREADY_FULFILLED, STOPPED_NEEDS_UNBIND, IGNORED
        }

        public static StripeCycleOrderResult readyForFulfillment(BillingOrderDO order) {
            return new StripeCycleOrderResult(Outcome.READY_FOR_FULFILLMENT, order, null, null, null);
        }

        public static StripeCycleOrderResult alreadyFulfilled(BillingOrderDO order) {
            return new StripeCycleOrderResult(Outcome.ALREADY_FULFILLED, order, null, null, null);
        }

        public static StripeCycleOrderResult stoppedNeedsUnbind(String subNo) {
            return stoppedNeedsUnbind(null, null, subNo);
        }

        public static StripeCycleOrderResult stoppedNeedsUnbind(BillingOrderDO order, Long refundId, String subNo) {
            return new StripeCycleOrderResult(
                    Outcome.STOPPED_NEEDS_UNBIND, order, refundId, subNo, "SUBSCRIPTION_STOPPED");
        }

        public static StripeCycleOrderResult ignored(String reason) {
            return new StripeCycleOrderResult(Outcome.IGNORED, null, null, null, reason);
        }
    }

    /** 支付宝周期扣款 INIT 建单结果。 */
    public record AlipayCycleInitResult(Outcome outcome, BillingOrderDO order) {
        public enum Outcome {
            CREATED, EXISTING, CONFLICT_MANUAL_ACTIVE, IN_FLIGHT_CYCLE_EXISTS
        }

        public static AlipayCycleInitResult created(BillingOrderDO order) {
            return new AlipayCycleInitResult(Outcome.CREATED, order);
        }

        public static AlipayCycleInitResult existing(BillingOrderDO order) {
            return new AlipayCycleInitResult(Outcome.EXISTING, order);
        }

        public static AlipayCycleInitResult conflictManualActive() {
            return new AlipayCycleInitResult(Outcome.CONFLICT_MANUAL_ACTIVE, null);
        }

        public static AlipayCycleInitResult inFlightCycleExists(BillingOrderDO order) {
            return new AlipayCycleInitResult(Outcome.IN_FLIGHT_CYCLE_EXISTS, order);
        }
    }

    /** 扣款失败状态转移结果。 */
    public record FailureTransitionResult(boolean shouldAlert,
                                          BillingSubscriptionDO subscription,
                                          int targetCycleSeq,
                                          int attemptNo,
                                          LocalDateTime graceUntil,
                                          boolean shouldSyncTenantGrace,
                                          boolean graceExhausted,
                                          boolean replayIdempotentSync) {

        /** 兼容 7 参构造。 */
        public FailureTransitionResult(boolean shouldAlert, BillingSubscriptionDO subscription, int targetCycleSeq,
                                       int attemptNo, LocalDateTime graceUntil, boolean shouldSyncTenantGrace,
                                       boolean graceExhausted) {
            this(shouldAlert, subscription, targetCycleSeq, attemptNo, graceUntil,
                    shouldSyncTenantGrace, graceExhausted, false);
        }

        public static FailureTransitionResult noop() {
            return new FailureTransitionResult(false, null, 0, 0, null, false, false, false);
        }
    }

    /** Stripe PAST_DUE 12h 重试 CAS 抢占结果。 */
    public record StripeRetryClaimResult(Outcome outcome,
                                         BillingSubscriptionDO subscription,
                                         int claimedAttemptNo,
                                         boolean lastAttempt) {
        public enum Outcome {
            CLAIMED, EXHAUSTED_NEED_VERIFY, SKIP
        }

        public static StripeRetryClaimResult claimed(BillingSubscriptionDO sub, int attemptNo, boolean lastAttempt) {
            return new StripeRetryClaimResult(Outcome.CLAIMED, sub, attemptNo, lastAttempt);
        }

        public static StripeRetryClaimResult exhaustedNeedVerify(BillingSubscriptionDO sub) {
            return new StripeRetryClaimResult(Outcome.EXHAUSTED_NEED_VERIFY, sub, 0, true);
        }

        public static StripeRetryClaimResult skip() {
            return new StripeRetryClaimResult(Outcome.SKIP, null, 0, false);
        }
    }

    /** 平台管理员解绑结果。 */
    public record CancelResult(BillingSubscriptionDO subscription,
                               boolean transitioned,
                               boolean needsRemoteUnbind,
                               boolean shouldClearTenantGrace) {
    }

    /** 支付方回调同步结果。 */
    public record ProviderSyncResult(Outcome outcome, BillingSubscriptionDO subscription, boolean shouldClearTenantGrace) {
        public enum Outcome {
            NOOP, UNBOUND_BY_PROVIDER, FORCE_IMMEDIATE_UNBIND
        }

        public static ProviderSyncResult noop() {
            return new ProviderSyncResult(Outcome.NOOP, null, false);
        }

        public static ProviderSyncResult unboundByProvider(BillingSubscriptionDO sub, boolean clearGrace) {
            return new ProviderSyncResult(Outcome.UNBOUND_BY_PROVIDER, sub, clearGrace);
        }

        public static ProviderSyncResult forceImmediateUnbind(BillingSubscriptionDO sub) {
            return new ProviderSyncResult(Outcome.FORCE_IMMEDIATE_UNBIND, sub, false);
        }
    }

    /** 生命周期钩子事务内冻结的单条订阅摘要（供 afterCommit 清理宽限期、远程解绑与站内信通知）。 */
    public record FrozenSubscription(BillingSubscriptionDO subscription,
                                     boolean wasPastDue,
                                     boolean needsRemoteUnbind) {
    }
}
