package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantNotificationPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanDowngradeGuardPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator;
import com.yonagi.verse.modules.tenant.api.TenantSubscriptionLifecyclePort;
import com.yonagi.verse.modules.tenant.infra.config.TenantPlanProperties;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 团队租户付费套餐到期自动降级服务。
 *
 * <p>严格遵循：1）仅处理 {@code type='TEAM'} 且 {@code plan_expire_at IS NOT NULL} 的已超期租户，
 * 绝不误降级历史免支付直连升级租户；2）调用纯只读 {@link TenantPlanDowngradeGuardPort} 裁决后，
 * 所有对 {@code t_tenant} 的降级或自愈同步均在持有 {@code t_tenant FOR UPDATE} 锁后原子完成；
 * 3）降级不写入付费履约账本 {@code t_tenant_plan_fulfillment}，仅记录系统租户动态与站内信，超限资源自动进入现有软锁定。</p>
 */
@Slf4j
@Service
public class TenantPlanExpirationService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String TENANT_TYPE_TEAM = "TEAM";

    private final TenantMapper tenantMapper;
    private final TenantPlanProperties planProperties;
    private final TenantActivityPort activityPort;
    private final TenantNotificationPort notificationPort;
    private final TenantRateLimitInvalidator rateLimitInvalidator;
    private final StringRedisTemplate stringRedisTemplate;
    private final MeterRegistry meterRegistry;
    private final List<TenantPlanDowngradeGuardPort> downgradeGuards;
    private final List<TenantSubscriptionLifecyclePort> lifecycleListeners;
    private final TransactionTemplate readCommittedTxTemplate;
    private final Clock clock;

    /** Spring 主构造器，自动装配只读降级守卫、订阅生命周期归档监听与事务模板。 */
    @Autowired
    public TenantPlanExpirationService(TenantMapper tenantMapper,
                                       TenantPlanProperties planProperties,
                                       TenantActivityPort activityPort,
                                       TenantNotificationPort notificationPort,
                                       TenantRateLimitInvalidator rateLimitInvalidator,
                                       StringRedisTemplate stringRedisTemplate,
                                       MeterRegistry meterRegistry,
                                       List<TenantPlanDowngradeGuardPort> downgradeGuards,
                                       List<TenantSubscriptionLifecyclePort> lifecycleListeners,
                                       ObjectProvider<PlatformTransactionManager> txManagerProvider) {
        this(tenantMapper, planProperties, activityPort, notificationPort, rateLimitInvalidator,
                stringRedisTemplate, meterRegistry, downgradeGuards, lifecycleListeners,
                txManagerProvider == null ? null : txManagerProvider.getIfAvailable(),
                Clock.system(SHANGHAI));
    }

    /** 支持固定时钟的单测构造器（无事务管理器时直接内联执行）。 */
    public TenantPlanExpirationService(TenantMapper tenantMapper,
                                       TenantPlanProperties planProperties,
                                       TenantActivityPort activityPort,
                                       TenantNotificationPort notificationPort,
                                       TenantRateLimitInvalidator rateLimitInvalidator,
                                       StringRedisTemplate stringRedisTemplate,
                                       MeterRegistry meterRegistry,
                                       List<TenantPlanDowngradeGuardPort> downgradeGuards,
                                       List<TenantSubscriptionLifecyclePort> lifecycleListeners,
                                       Clock clock) {
        this(tenantMapper, planProperties, activityPort, notificationPort, rateLimitInvalidator,
                stringRedisTemplate, meterRegistry, downgradeGuards, lifecycleListeners, null, clock);
    }

    /** 完整构造器（显式传入事务管理器与时钟）。 */
    public TenantPlanExpirationService(TenantMapper tenantMapper,
                                       TenantPlanProperties planProperties,
                                       TenantActivityPort activityPort,
                                       TenantNotificationPort notificationPort,
                                       TenantRateLimitInvalidator rateLimitInvalidator,
                                       StringRedisTemplate stringRedisTemplate,
                                       MeterRegistry meterRegistry,
                                       List<TenantPlanDowngradeGuardPort> downgradeGuards,
                                       List<TenantSubscriptionLifecyclePort> lifecycleListeners,
                                       PlatformTransactionManager transactionManager,
                                       Clock clock) {
        this.tenantMapper = tenantMapper;
        this.planProperties = planProperties;
        this.activityPort = activityPort;
        this.notificationPort = notificationPort;
        this.rateLimitInvalidator = rateLimitInvalidator;
        this.stringRedisTemplate = stringRedisTemplate;
        this.meterRegistry = meterRegistry;
        this.downgradeGuards = downgradeGuards == null ? List.of() : List.copyOf(downgradeGuards);
        this.lifecycleListeners = lifecycleListeners == null ? List.of() : List.copyOf(lifecycleListeners);
        if (transactionManager != null) {
            TransactionTemplate tpl = new TransactionTemplate(transactionManager);
            tpl.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            this.readCommittedTxTemplate = tpl;
        } else {
            this.readCommittedTxTemplate = null;
        }
        this.clock = clock == null ? Clock.system(SHANGHAI) : clock;
    }

    /**
     * 对单个到期候选租户执行事务外预检与持锁复检后原子降级/自愈同步。
     *
     * @param candidate 到期候选租户快照
     * @return 处理结果
     */
    public ExpirationOutcome processExpiredCandidate(TenantDO candidate) {
        if (candidate == null || candidate.getTenantId() == null) {
            return ExpirationOutcome.SKIPPED;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        int bufferMinutes = Math.max(0, planProperties.getExpirationBufferMinutes());
        LocalDateTime cutoff = now.minusMinutes(bufferMinutes);

        // 1. 事务外纯只读预检：命中 DEFER 立即返回，不开启读写事务、不碰 t_tenant 行锁。
        TenantPlanDowngradeGuardPort.DowngradeDecision precheck = evaluateGuards(candidate, now);
        if (precheck.action() == TenantPlanDowngradeGuardPort.Action.DEFER) {
            recordMetric(candidate.getPlanTier(), "deferred");
            return ExpirationOutcome.DEFERRED;
        }

        // 2. 开启 READ_COMMITTED 事务，获取 t_tenant FOR UPDATE 后二次复检守卫，彻底消除 TOCTOU 窗口。
        if (readCommittedTxTemplate != null) {
            ExpirationOutcome result = readCommittedTxTemplate.execute(
                    status -> processLockedCandidateInTx(candidate.getTenantId(), now, cutoff));
            return result == null ? ExpirationOutcome.SKIPPED : result;
        }
        return processLockedCandidateInTx(candidate.getTenantId(), now, cutoff);
    }

    private ExpirationOutcome processLockedCandidateInTx(Long tenantId,
                                                         LocalDateTime now,
                                                         LocalDateTime cutoff) {
        TenantDO locked = tenantMapper.selectTenantForFulfillmentUpdate(tenantId);
        if (locked == null || !Integer.valueOf(1).equals(locked.getStatus())
                || !Integer.valueOf(0).equals(locked.getDelFlag())
                || !TENANT_TYPE_TEAM.equals(locked.getType())) {
            return ExpirationOutcome.SKIPPED;
        }

        TenantPlanTier currentPlan = TenantPlanPolicy.effectiveTier(locked.getType(), locked.getPlanTier());
        if (currentPlan == TenantPlanTier.FREE || locked.getPlanExpireAt() == null) {
            return ExpirationOutcome.SKIPPED;
        }

        // 持锁状态下二次复核降级守卫，防止并发刚落库 PAID 周期单或刚进入 PAST_DUE 被误降级。
        TenantPlanDowngradeGuardPort.DowngradeDecision guardDecision = evaluateGuards(locked, now);
        if (guardDecision.action() == TenantPlanDowngradeGuardPort.Action.DEFER) {
            recordMetric(currentPlan.name(), "deferred");
            return ExpirationOutcome.DEFERRED;
        }

        long currentVersion = locked.getPlanVersion() == null ? 0L : locked.getPlanVersion();
        if (guardDecision.action() == TenantPlanDowngradeGuardPort.Action.SYNC_EXPIRE_AT
                && guardDecision.targetTime() != null
                && guardDecision.targetTime().isAfter(locked.getPlanExpireAt())) {
            int healed = tenantMapper.syncPlanExpireAt(locked.getTenantId(), currentVersion, guardDecision.targetTime());
            if (healed != 1) {
                return ExpirationOutcome.SKIPPED;
            }
            recordMetric(currentPlan.name(), "healed_expire");
            log.info("tenant_plan_expire_healed tenantId={} oldExpireAt={} newExpireAt={} reason={}",
                    locked.getTenantId(), locked.getPlanExpireAt(), guardDecision.targetTime(), guardDecision.reason());
            return ExpirationOutcome.HEALED;
        }

        if (guardDecision.action() == TenantPlanDowngradeGuardPort.Action.SYNC_GRACE_UNTIL
                && guardDecision.targetTime() != null
                && (locked.getPlanGraceUntil() == null || guardDecision.targetTime().isAfter(locked.getPlanGraceUntil()))) {
            int healed = tenantMapper.updatePlanGraceUntil(locked.getTenantId(), guardDecision.targetTime());
            if (healed != 1) {
                return ExpirationOutcome.SKIPPED;
            }
            recordMetric(currentPlan.name(), "healed_grace");
            log.info("tenant_plan_grace_healed tenantId={} newGraceUntil={} reason={}",
                    locked.getTenantId(), guardDecision.targetTime(), guardDecision.reason());
            return ExpirationOutcome.HEALED;
        }

        LocalDateTime effectiveExpireAt = computeEffectiveExpireAt(locked.getPlanExpireAt(), locked.getPlanGraceUntil());
        if (effectiveExpireAt == null || effectiveExpireAt.isAfter(cutoff)) {
            return ExpirationOutcome.SKIPPED;
        }

        long nextVersion = Math.addExact(currentVersion, 1L);
        int updated = tenantMapper.downgradeExpiredTenant(locked.getTenantId(), currentVersion, nextVersion, cutoff, now);
        if (updated != 1) {
            return ExpirationOutcome.SKIPPED;
        }

        for (TenantSubscriptionLifecyclePort listener : lifecycleListeners) {
            if (listener != null) {
                listener.onTenantPlanDowngradedInTx(locked.getTenantId());
            }
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("oldPlan", currentPlan.name());
        details.put("newPlan", TenantPlanTier.FREE.name());
        details.put("planExpireAt", locked.getPlanExpireAt().toString());
        details.put("reason", guardDecision.reason() == null ? "PLAN_EXPIRED" : guardDecision.reason());
        activityPort.recordSystemPlanActivity(
                locked.getTenantId(),
                "plan-downgrade-" + locked.getTenantId() + "-v" + nextVersion,
                TenantActivityType.TENANT_PLAN_DOWNGRADED,
                locked.getName(),
                details);

        List<Long> adminIds = tenantMapper.selectActiveAdminUserIds(locked.getTenantId());
        if (adminIds != null && !adminIds.isEmpty()) {
            notificationPort.publishNotification(
                    locked.getTenantId(),
                    "SYSTEM",
                    "WARNING",
                    "租户方案已到期并降级为免费版",
                    "团队租户「" + locked.getName() + "」的" + currentPlan.displayName()
                            + "方案已到期未续费，已自动降级为免费版。存量超额资源将保持只读软锁定不会删除，随时可重新升级恢复全部权益。",
                    null,
                    adminIds);
        }

        registerAfterCommitInvalidation(locked.getTenantId());
        recordMetric(currentPlan.name(), "downgraded");
        log.info("tenant_plan_expired_downgraded tenantId={} oldPlan={} planVersion={} previousExpireAt={} reason={}",
                locked.getTenantId(), currentPlan.name(), nextVersion, locked.getPlanExpireAt(), guardDecision.reason());
        return ExpirationOutcome.DOWNGRADED;
    }

    /** 计算有效到期截止时间（与数据库生成列 plan_effective_expire_at 语义严格一致）。 */
    public static LocalDateTime computeEffectiveExpireAt(LocalDateTime planExpireAt, LocalDateTime planGraceUntil) {
        if (planExpireAt == null) {
            return null;
        }
        if (planGraceUntil != null && planGraceUntil.isAfter(planExpireAt)) {
            return planGraceUntil;
        }
        return planExpireAt;
    }

    private TenantPlanDowngradeGuardPort.DowngradeDecision evaluateGuards(TenantDO candidate, LocalDateTime now) {
        String allowReason = null;
        for (TenantPlanDowngradeGuardPort guard : downgradeGuards) {
            if (guard == null) {
                continue;
            }
            TenantPlanDowngradeGuardPort.DowngradeDecision decision = guard.evaluateDowngrade(
                    candidate.getTenantId(), candidate.getPlanExpireAt(), candidate.getPlanGraceUntil(), now);
            if (decision == null) {
                continue;
            }
            if (decision.action() != TenantPlanDowngradeGuardPort.Action.ALLOW) {
                return decision;
            }
            if (allowReason == null && decision.reason() != null && !decision.reason().isBlank()) {
                allowReason = decision.reason();
            }
        }
        return TenantPlanDowngradeGuardPort.DowngradeDecision.allow(
                allowReason == null ? "PLAN_EXPIRED" : allowReason);
    }

    private void registerAfterCommitInvalidation(Long tenantId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            invalidateCachesSafely(tenantId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                invalidateCachesSafely(tenantId);
            }
        });
    }

    private void invalidateCachesSafely(Long tenantId) {
        try {
            stringRedisTemplate.delete(RedisKeyConstant.TENANT_INFO_KEY + tenantId);
        } catch (RuntimeException ex) {
            log.warn("tenant_plan_downgrade_cache_delete_failed tenantId={}", tenantId, ex);
        }
        try {
            rateLimitInvalidator.invalidateTenantRpm(tenantId);
        } catch (RuntimeException ex) {
            log.warn("tenant_plan_downgrade_ratelimit_invalidate_failed tenantId={}", tenantId, ex);
        }
    }

    private void recordMetric(String fromPlan, String outcome) {
        meterRegistry.counter("verse.tenant.plan.expire_downgrade.total",
                "fromPlan", fromPlan == null ? "UNKNOWN" : fromPlan,
                "outcome", outcome).increment();
    }

    /** 单条到期租户处理结果枚举。 */
    public enum ExpirationOutcome {
        /** 已原子降级回免费版。 */
        DOWNGRADED,
        /** 在途扣款或缓冲期内暂缓降级。 */
        DEFERRED,
        /** 检测到字段漂移并已自愈同步到期/宽限时间。 */
        HEALED,
        /** 状态已变更或无需处理跳过。 */
        SKIPPED
    }
}
