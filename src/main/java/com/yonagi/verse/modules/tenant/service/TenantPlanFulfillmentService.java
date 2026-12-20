package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentCommand;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanRefundBarrierCommand;
import com.yonagi.verse.modules.tenant.api.TenantPlanRefundBarrierResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanSubscriptionReadPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.TenantPlanFulfillmentDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantPlanFulfillmentMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Locale;

/**
 * 租户套餐付费订单系统态幂等履约服务。
 *
 * <p>严格遵循顺序：1）无状态过滤行锁 {@code t_tenant}；2）先查 {@code t_tenant_plan_fulfillment} 判幂等；
 * 3）校验活跃团队租户与实时方案资格；4）先插幂等账本表，再更新 {@code t_tenant} 并写入动态 Outbox；
 * 5）事务提交后失效租户限流缓存（{@code @QueryCached} 由 {@code QueryWriteInterceptor} 统一失效）。</p>
 */
@Slf4j
@Service
public class TenantPlanFulfillmentService implements TenantPlanFulfillmentPort {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String ORDER_TYPE_UPGRADE = "UPGRADE";
    private static final String ORDER_TYPE_RENEW = "RENEW";
    private static final String CYCLE_MONTHLY = "MONTHLY";
    private static final String CYCLE_YEARLY = "YEARLY";
    private static final String TENANT_TYPE_TEAM = "TEAM";
    private static final String STATUS_FULFILLED = "FULFILLED";
    private static final String STATUS_ABORTED_FOR_REFUND = "ABORTED_FOR_REFUND";

    private final TenantMapper tenantMapper;
    private final TenantPlanFulfillmentMapper fulfillmentMapper;
    private final TenantActivityRecorder activityRecorder;
    private final TenantRateLimitInvalidator rateLimitInvalidator;
    private final MeterRegistry meterRegistry;
    private final TenantPlanSubscriptionReadPort subscriptionReadPort;
    private final Clock clock = Clock.system(SHANGHAI);

    @Autowired
    public TenantPlanFulfillmentService(TenantMapper tenantMapper,
                                        TenantPlanFulfillmentMapper fulfillmentMapper,
                                        TenantActivityRecorder activityRecorder,
                                        TenantRateLimitInvalidator rateLimitInvalidator,
                                        MeterRegistry meterRegistry,
                                        ObjectProvider<TenantPlanSubscriptionReadPort> subscriptionReadPortProvider) {
        this(tenantMapper, fulfillmentMapper, activityRecorder, rateLimitInvalidator, meterRegistry,
                subscriptionReadPortProvider == null ? null : subscriptionReadPortProvider.getIfAvailable());
    }

    /** 兼容 5 参既有单测构造器。 */
    public TenantPlanFulfillmentService(TenantMapper tenantMapper,
                                        TenantPlanFulfillmentMapper fulfillmentMapper,
                                        TenantActivityRecorder activityRecorder,
                                        TenantRateLimitInvalidator rateLimitInvalidator,
                                        MeterRegistry meterRegistry) {
        this(tenantMapper, fulfillmentMapper, activityRecorder, rateLimitInvalidator, meterRegistry,
                (TenantPlanSubscriptionReadPort) null);
    }

    /** 支持显式注入订阅只读端口的单测构造器。 */
    public TenantPlanFulfillmentService(TenantMapper tenantMapper,
                                        TenantPlanFulfillmentMapper fulfillmentMapper,
                                        TenantActivityRecorder activityRecorder,
                                        TenantRateLimitInvalidator rateLimitInvalidator,
                                        MeterRegistry meterRegistry,
                                        TenantPlanSubscriptionReadPort subscriptionReadPort) {
        this.tenantMapper = tenantMapper;
        this.fulfillmentMapper = fulfillmentMapper;
        this.activityRecorder = activityRecorder;
        this.rateLimitInvalidator = rateLimitInvalidator;
        this.meterRegistry = meterRegistry;
        this.subscriptionReadPort = subscriptionReadPort;
    }

    @Override
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public TenantPlanFulfillmentResult fulfillPaidOrder(TenantPlanFulfillmentCommand command) {
        if (command == null || command.orderNo() == null || command.orderNo().isBlank()
                || command.tenantId() == null || command.targetPlan() == null
                || command.targetPlan() == TenantPlanTier.FREE) {
            return TenantPlanFulfillmentResult.permanentConflict(null, "INVALID_FULFILLMENT_COMMAND");
        }
        String orderType = normalizeUpper(command.orderType());
        String billingCycle = normalizeUpper(command.billingCycle());
        if (!ORDER_TYPE_UPGRADE.equals(orderType) && !ORDER_TYPE_RENEW.equals(orderType)) {
            return TenantPlanFulfillmentResult.permanentConflict(null, "INVALID_ORDER_TYPE");
        }
        if (!CYCLE_MONTHLY.equals(billingCycle) && !CYCLE_YEARLY.equals(billingCycle)) {
            return TenantPlanFulfillmentResult.permanentConflict(null, "INVALID_BILLING_CYCLE");
        }

        // 1. 遵循全局锁序首锁 t_tenant，不过滤 status/del_flag 以防止租户停用后重放误判已履约单。
        TenantDO tenant = tenantMapper.selectTenantForFulfillmentUpdate(command.tenantId());

        // 2. 先查履约幂等账本：已履约直接返回 ALREADY_FULFILLED；若已被退款写入墓碑则永久拒绝对该单履约。
        TenantPlanFulfillmentDO existing = fulfillmentMapper.selectByOrderNo(command.orderNo());
        if (existing != null) {
            if (isAbortedForRefund(existing)) {
                recordMetric(orderType, "blocked_aborted_for_refund");
                return TenantPlanFulfillmentResult.permanentConflict(
                        tenant == null ? null : TenantPlanPolicy.effectiveTier(tenant.getType(), tenant.getPlanTier()),
                        "ORDER_ABORTED_FOR_REFUND");
            }
            recordMetric(orderType, "already_fulfilled");
            return toAlreadyFulfilled(existing);
        }

        // 3. 校验租户活跃性、团队类型与实时方案资格。
        if (tenant == null || !Integer.valueOf(1).equals(tenant.getStatus())
                || !Integer.valueOf(0).equals(tenant.getDelFlag())) {
            recordMetric(orderType, "conflict_tenant_inactive");
            return TenantPlanFulfillmentResult.permanentConflict(null, "TENANT_INACTIVE");
        }
        TenantPlanTier currentPlan = TenantPlanPolicy.effectiveTier(tenant.getType(), tenant.getPlanTier());
        if (!TENANT_TYPE_TEAM.equals(tenant.getType())) {
            recordMetric(orderType, "conflict_not_team");
            return TenantPlanFulfillmentResult.permanentConflict(currentPlan, "TENANT_NOT_TEAM");
        }
        TenantPlanTier targetPlan = command.targetPlan();
        if (ORDER_TYPE_UPGRADE.equals(orderType) && !targetPlan.isHigherThan(currentPlan)) {
            recordMetric(orderType, "conflict_upgrade_target");
            return TenantPlanFulfillmentResult.permanentConflict(currentPlan, "PLAN_ALREADY_AT_OR_ABOVE_TARGET");
        }
        if (ORDER_TYPE_RENEW.equals(orderType) && (currentPlan == TenantPlanTier.FREE || targetPlan != currentPlan)) {
            recordMetric(orderType, "conflict_renew_mismatch");
            return TenantPlanFulfillmentResult.permanentConflict(currentPlan, "RENEW_PLAN_MISMATCH");
        }

        // 4. 计算新到期时间（UPGRADE 从 now 重算周期；RENEW 从 max(now, currentExpire) 顺延；自动续费再与渠道权威到期取较大值）。
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime computedExpireAt = computeNextExpireAt(orderType, billingCycle, tenant.getPlanExpireAt(), now);
        LocalDateTime newExpireAt = resolveEffectiveExpireAt(computedExpireAt, command.authoritativeExpireAt());
        long currentVersion = tenant.getPlanVersion() == null ? 0L : tenant.getPlanVersion();
        long nextVersion = Math.addExact(currentVersion, 1L);

        // 5. 先落库履约幂等账本（uk_order_no），再原子更新 t_tenant。
        TenantPlanFulfillmentDO record = new TenantPlanFulfillmentDO();
        record.setOrderNo(command.orderNo());
        record.setStatus(STATUS_FULFILLED);
        record.setTenantId(command.tenantId());
        record.setOperatorId(command.operatorId());
        record.setOrderType(orderType);
        record.setFromPlanTier(currentPlan.name());
        record.setTargetPlanTier(targetPlan.name());
        record.setBillingCycle(billingCycle);
        record.setPreviousExpireAt(tenant.getPlanExpireAt());
        record.setNewExpireAt(newExpireAt);
        record.setAppliedPlanVersion(nextVersion);
        record.setCreateTime(now);
        try {
            fulfillmentMapper.insert(record);
        } catch (DuplicateKeyException ex) {
            TenantPlanFulfillmentDO concurrent = fulfillmentMapper.selectByOrderNo(command.orderNo());
            if (concurrent != null) {
                if (isAbortedForRefund(concurrent)) {
                    recordMetric(orderType, "blocked_aborted_for_refund");
                    return TenantPlanFulfillmentResult.permanentConflict(currentPlan, "ORDER_ABORTED_FOR_REFUND");
                }
                recordMetric(orderType, "already_fulfilled");
                return toAlreadyFulfilled(concurrent);
            }
            throw ex;
        }

        int updated = tenantMapper.upgradePlanWithExpireAt(
                command.tenantId(), currentVersion, nextVersion, targetPlan.name(), now, newExpireAt);
        if (updated != 1) {
            throw new ServerException(TenantErrorCodeEnum.TENANT_UPDATE_ERROR);
        }

        recordActivity(command, tenant.getName(), orderType, currentPlan, targetPlan, billingCycle, newExpireAt);
        registerAfterCommitInvalidation(command.tenantId());

        recordMetric(orderType, "fulfilled");
        log.info("tenant_plan_fulfilled orderNo={} tenantId={} orderType={} oldPlan={} newPlan={} "
                        + "billingCycle={} planVersion={} planExpireAt={}",
                command.orderNo(), command.tenantId(), orderType, currentPlan.name(), targetPlan.name(),
                billingCycle, nextVersion, newExpireAt);
        return TenantPlanFulfillmentResult.fulfilled(currentPlan, targetPlan, nextVersion, newExpireAt);
    }

    @Override
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public TenantPlanRefundBarrierResult reserveRefundBarrier(TenantPlanRefundBarrierCommand command) {
        if (command == null || command.orderNo() == null || command.orderNo().isBlank() || command.tenantId() == null) {
            throw new IllegalArgumentException("Invalid refund barrier command");
        }
        // 与 fulfillPaidOrder 严格保持完全一致的锁序：首锁 t_tenant，再凭 uk_order_no 原子互斥。
        TenantDO tenant = tenantMapper.selectTenantForFulfillmentUpdate(command.tenantId());
        TenantPlanFulfillmentDO existing = fulfillmentMapper.selectByOrderNo(command.orderNo());
        if (existing != null) {
            if (isAbortedForRefund(existing)) {
                return TenantPlanRefundBarrierResult.BARRIER_RESERVED;
            }
            log.error("tenant_plan_refund_barrier_blocked_fulfilled orderNo={} tenantId={} reason={}",
                    command.orderNo(), command.tenantId(), command.reasonCode());
            return TenantPlanRefundBarrierResult.ALREADY_FULFILLED;
        }

        LocalDateTime now = LocalDateTime.now(clock);
        String fromTier = resolveBarrierFromTier(command.fromPlanTier(), tenant);
        String targetTier = command.targetPlan() == null ? TenantPlanTier.STANDARD.name() : command.targetPlan().name();
        String orderType = normalizeUpper(command.orderType());
        String billingCycle = normalizeUpper(command.billingCycle());

        TenantPlanFulfillmentDO tombstone = new TenantPlanFulfillmentDO();
        tombstone.setOrderNo(command.orderNo());
        tombstone.setStatus(STATUS_ABORTED_FOR_REFUND);
        tombstone.setTenantId(command.tenantId());
        tombstone.setOperatorId(command.operatorId() == null ? 0L : command.operatorId());
        tombstone.setOrderType(orderType.isEmpty() ? ORDER_TYPE_UPGRADE : orderType);
        tombstone.setFromPlanTier(fromTier);
        tombstone.setTargetPlanTier(targetTier);
        tombstone.setBillingCycle(billingCycle.isEmpty() ? CYCLE_MONTHLY : billingCycle);
        tombstone.setPreviousExpireAt(tenant == null ? null : tenant.getPlanExpireAt());
        tombstone.setNewExpireAt(null);
        tombstone.setAppliedPlanVersion(null);
        tombstone.setCreateTime(now);
        try {
            fulfillmentMapper.insert(tombstone);
            log.info("tenant_plan_refund_barrier_reserved orderNo={} tenantId={} reason={}",
                    command.orderNo(), command.tenantId(), command.reasonCode());
            return TenantPlanRefundBarrierResult.BARRIER_RESERVED;
        } catch (DuplicateKeyException ex) {
            TenantPlanFulfillmentDO concurrent = fulfillmentMapper.selectByOrderNo(command.orderNo());
            if (concurrent != null) {
                return isAbortedForRefund(concurrent)
                        ? TenantPlanRefundBarrierResult.BARRIER_RESERVED
                        : TenantPlanRefundBarrierResult.ALREADY_FULFILLED;
            }
            throw ex;
        }
    }

    private static boolean isAbortedForRefund(TenantPlanFulfillmentDO row) {
        return row != null && STATUS_ABORTED_FOR_REFUND.equalsIgnoreCase(row.getStatus());
    }

    private static String resolveBarrierFromTier(String snapshotTier, TenantDO tenant) {
        if (snapshotTier != null && !snapshotTier.isBlank()) {
            return snapshotTier.trim().toUpperCase(Locale.ROOT);
        }
        if (tenant != null) {
            return TenantPlanPolicy.effectiveTier(tenant.getType(), tenant.getPlanTier()).name();
        }
        return TenantPlanTier.FREE.name();
    }

    @Override
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void updatePlanGraceUntil(Long tenantId, LocalDateTime graceUntil) {
        if (tenantId == null) {
            return;
        }
        if (graceUntil == null) {
            tenantMapper.updatePlanGraceUntil(tenantId, null);
            return;
        }
        // 非空宽限写入必须加租户排他锁并复核付费态与 PAST_DUE 事实，防止迟到扣款失败线程污染免费版或复活已取消订阅宽限期。
        TenantDO locked = tenantMapper.selectTenantForFulfillmentUpdate(tenantId);
        if (locked == null || !Integer.valueOf(1).equals(locked.getStatus())
                || !Integer.valueOf(0).equals(locked.getDelFlag())
                || !TENANT_TYPE_TEAM.equals(locked.getType())) {
            return;
        }
        TenantPlanTier currentPlan = TenantPlanPolicy.effectiveTier(locked.getType(), locked.getPlanTier());
        if (currentPlan == TenantPlanTier.FREE || locked.getPlanExpireAt() == null) {
            return;
        }
        if (subscriptionReadPort != null && !subscriptionReadPort.hasPastDueAutoRenewal(tenantId)) {
            return;
        }
        tenantMapper.updatePlanGraceUntil(tenantId, graceUntil);
    }

    @Override
    public LocalDateTime findPlanExpireAt(Long tenantId) {
        if (tenantId == null) {
            return null;
        }
        return tenantMapper.selectPlanExpireAt(tenantId);
    }

    /** 合并自然月计算结果与渠道权威到期时间（取较大值，杜绝 Stripe 月末或支付宝凌晨/月底签约提前误降级）。 */
    public static LocalDateTime resolveEffectiveExpireAt(LocalDateTime computedExpireAt,
                                                         LocalDateTime authoritativeExpireAt) {
        if (authoritativeExpireAt == null) {
            return computedExpireAt;
        }
        if (computedExpireAt == null || authoritativeExpireAt.isAfter(computedExpireAt)) {
            return authoritativeExpireAt;
        }
        return computedExpireAt;
    }

    /** 计算升级或续费后的新到期时间（使用 java.time 日历加月/加年，不硬编码 365 天）。 */
    public static LocalDateTime computeNextExpireAt(String orderType,
                                                    String billingCycle,
                                                    LocalDateTime previousExpireAt,
                                                    LocalDateTime now) {
        LocalDateTime base = now;
        if (ORDER_TYPE_RENEW.equals(orderType) && previousExpireAt != null && previousExpireAt.isAfter(now)) {
            base = previousExpireAt;
        }
        if (CYCLE_YEARLY.equals(billingCycle)) {
            return base.plusYears(1);
        }
        return base.plusMonths(1);
    }

    private void recordActivity(TenantPlanFulfillmentCommand command,
                                String tenantName,
                                String orderType,
                                TenantPlanTier currentPlan,
                                TenantPlanTier targetPlan,
                                String billingCycle,
                                LocalDateTime newExpireAt) {
        if (ORDER_TYPE_RENEW.equals(orderType)) {
            activityRecorder.recordToggle(command.tenantId(), TenantActivityDraft.of(
                            TenantActivityType.TENANT_PLAN_RENEWED)
                    .actor(command.operatorId())
                    .target(TenantActivityTargetType.TENANT, command.tenantId(), tenantName)
                    .detail("plan", targetPlan.name())
                    .detail("billingCycle", billingCycle)
                    .detail("orderNo", command.orderNo())
                    .detail("planExpireAt", newExpireAt.toString()));
            return;
        }
        activityRecorder.recordToggle(command.tenantId(), TenantActivityDraft.of(
                        TenantActivityType.TENANT_PLAN_UPGRADED)
                .actor(command.operatorId())
                .target(TenantActivityTargetType.TENANT, command.tenantId(), tenantName)
                .detail("oldPlan", currentPlan.name())
                .detail("newPlan", targetPlan.name())
                .detail("billingCycle", billingCycle)
                .detail("orderNo", command.orderNo())
                .detail("planExpireAt", newExpireAt.toString()));
    }

    private void registerAfterCommitInvalidation(Long tenantId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            invalidateRateLimitSafely(tenantId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                invalidateRateLimitSafely(tenantId);
            }
        });
    }

    private void invalidateRateLimitSafely(Long tenantId) {
        try {
            rateLimitInvalidator.invalidateTenantRpm(tenantId);
        } catch (RuntimeException ex) {
            log.warn("tenant_plan_ratelimit_invalidate_failed tenantId={}", tenantId, ex);
        }
    }

    private TenantPlanFulfillmentResult toAlreadyFulfilled(TenantPlanFulfillmentDO existing) {
        return TenantPlanFulfillmentResult.alreadyFulfilled(
                TenantPlanTier.fromCodeOrDefault(existing.getFromPlanTier()),
                TenantPlanTier.fromCodeOrDefault(existing.getTargetPlanTier()),
                existing.getAppliedPlanVersion(),
                existing.getNewExpireAt());
    }

    private static String normalizeUpper(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    }

    private void recordMetric(String orderType, String outcome) {
        meterRegistry.counter("verse.billing.fulfillment.total",
                "orderType", orderType == null ? "UNKNOWN" : orderType,
                "outcome", outcome).increment();
    }
}
