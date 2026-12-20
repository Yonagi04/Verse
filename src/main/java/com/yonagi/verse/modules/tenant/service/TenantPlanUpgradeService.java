package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.api.TenantPlanUpgradeAuthorizationPort;
import com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator;
import com.yonagi.verse.modules.tenant.api.TenantSubscriptionLifecyclePort;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanUpgradeReqDTO;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;

/**
 * 租户方案升级用例。
 *
 * <p>严格遵循全局锁序 {@code t_tenant -> t_user -> t_user_tenant}，仅允许活跃团队租户的管理员
 * 执行单调向上升级，并通过 {@link TenantPlanUpgradeAuthorizationPort} 为后续支付校验留出扩展点。</p>
 */
@Slf4j
@Service
public class TenantPlanUpgradeService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String DEFAULT_BILLING_CYCLE = "MONTHLY";

    private final TenantMapper tenantMapper;
    private final UserTenantMapper userTenantMapper;
    private final TenantPlanUpgradeAuthorizationPort upgradeAuthorizer;
    private final TenantActivityRecorder activityRecorder;
    private final TenantPlanQueryService planQueryService;
    private final TenantRateLimitInvalidator rateLimitInvalidator;
    private final StringRedisTemplate stringRedisTemplate;
    private final MeterRegistry meterRegistry;
    private final List<TenantSubscriptionLifecyclePort> subscriptionLifecycleListeners;

    /** 兼容既有 8 参单测构造器。 */
    public TenantPlanUpgradeService(TenantMapper tenantMapper,
                                    UserTenantMapper userTenantMapper,
                                    TenantPlanUpgradeAuthorizationPort upgradeAuthorizer,
                                    TenantActivityRecorder activityRecorder,
                                    TenantPlanQueryService planQueryService,
                                    TenantRateLimitInvalidator rateLimitInvalidator,
                                    StringRedisTemplate stringRedisTemplate,
                                    MeterRegistry meterRegistry) {
        this(tenantMapper, userTenantMapper, upgradeAuthorizer, activityRecorder, planQueryService,
                rateLimitInvalidator, stringRedisTemplate, meterRegistry, List.of());
    }

    /** Spring 主构造器，自动装配订阅生命周期同步监听。 */
    @Autowired
    public TenantPlanUpgradeService(TenantMapper tenantMapper,
                                    UserTenantMapper userTenantMapper,
                                    TenantPlanUpgradeAuthorizationPort upgradeAuthorizer,
                                    TenantActivityRecorder activityRecorder,
                                    TenantPlanQueryService planQueryService,
                                    TenantRateLimitInvalidator rateLimitInvalidator,
                                    StringRedisTemplate stringRedisTemplate,
                                    MeterRegistry meterRegistry,
                                    List<TenantSubscriptionLifecyclePort> subscriptionLifecycleListeners) {
        this.tenantMapper = tenantMapper;
        this.userTenantMapper = userTenantMapper;
        this.upgradeAuthorizer = upgradeAuthorizer;
        this.activityRecorder = activityRecorder;
        this.planQueryService = planQueryService;
        this.rateLimitInvalidator = rateLimitInvalidator;
        this.stringRedisTemplate = stringRedisTemplate;
        this.meterRegistry = meterRegistry;
        this.subscriptionLifecycleListeners = subscriptionLifecycleListeners == null
                ? List.of() : List.copyOf(subscriptionLifecycleListeners);
    }

    /** 在本地事务内完成团队租户方案升级，提交后失效租户信息与限流缓存。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public TenantPlanRespDTO upgradePlan(Long userId, Long tenantId, TenantPlanUpgradeReqDTO request) {
        TenantPlanTier targetPlan = TenantPlanTier.fromCode(request.getTargetPlan());
        if (targetPlan == null || targetPlan == TenantPlanTier.FREE) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_TRANSITION_INVALID);
        }
        String billingCycle = request.getBillingCycle() == null || request.getBillingCycle().isBlank()
                ? DEFAULT_BILLING_CYCLE : request.getBillingCycle();

        TenantDO tenant = tenantMapper.selectActiveTenantForUpdate(tenantId);
        if (tenant == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST);
        }
        if (userTenantMapper.lockActiveJoiningUser(userId) == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
        UserTenantDO membership = userTenantMapper.selectActiveMembershipForUpdate(userId, tenantId);
        if (membership == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }

        if ("PERSONAL".equals(tenant.getType())) {
            recordUpgradeMetric("FREE", targetPlan.name(), "rejected_personal");
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_PERSONAL_UPGRADE_FORBIDDEN);
        }
        if (!RoleEnum.valueOf(membership.getRole()).isAdmin()) {
            recordUpgradeMetric(tenant.getPlanTier(), targetPlan.name(), "rejected_permission");
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }

        long currentVersion = tenant.getPlanVersion() == null ? 0L : tenant.getPlanVersion();
        if (!Objects.equals(String.valueOf(currentVersion), request.getExpectedPlanVersion())) {
            recordUpgradeMetric(tenant.getPlanTier(), targetPlan.name(), "rejected_version");
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_VERSION_CONFLICT);
        }

        TenantPlanTier currentPlan = TenantPlanPolicy.effectiveTier(tenant.getType(), tenant.getPlanTier());
        if (!targetPlan.isHigherThan(currentPlan)) {
            recordUpgradeMetric(currentPlan.name(), targetPlan.name(), "rejected_transition");
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_TRANSITION_INVALID);
        }

        upgradeAuthorizer.authorizeUpgrade(tenantId, userId, currentPlan, targetPlan, billingCycle);

        long nextVersion = Math.addExact(currentVersion, 1L);
        LocalDateTime now = LocalDateTime.now(SHANGHAI);
        int updated = tenantMapper.upgradePlan(tenantId, currentVersion, nextVersion, targetPlan.name(), now);
        if (updated != 1) {
            throw new ServerException(TenantErrorCodeEnum.TENANT_UPDATE_ERROR);
        }

        for (TenantSubscriptionLifecyclePort listener : subscriptionLifecycleListeners) {
            if (listener != null) {
                listener.onPlanDirectlyUpgradedInTx(tenantId, targetPlan);
            }
        }

        activityRecorder.recordToggle(tenantId, TenantActivityDraft.of(TenantActivityType.TENANT_PLAN_UPGRADED)
                .actor(userId)
                .target(TenantActivityTargetType.TENANT, tenantId, tenant.getName())
                .detail("oldPlan", currentPlan.name())
                .detail("newPlan", targetPlan.name())
                .detail("billingCycle", billingCycle));

        registerAfterCommitInvalidation(tenantId);

        tenant.setPlanTier(targetPlan.name());
        tenant.setPlanVersion(nextVersion);
        tenant.setPlanUpdatedAt(now);
        tenant.setPlanExpireAt(null);
        tenant.setPlanGraceUntil(null);

        recordUpgradeMetric(currentPlan.name(), targetPlan.name(), "success");
        log.info("tenant_plan_upgraded tenantId={} userId={} oldPlan={} newPlan={} billingCycle={} planVersion={}",
                tenantId, userId, currentPlan.name(), targetPlan.name(), billingCycle, nextVersion);
        return planQueryService.assemble(tenant, membership.getRole(), userId);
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
            log.warn("tenant_plan_cache_delete_failed tenantId={}", tenantId, ex);
        }
        try {
            rateLimitInvalidator.invalidateTenantRpm(tenantId);
        } catch (RuntimeException ex) {
            log.warn("tenant_plan_ratelimit_invalidate_failed tenantId={}", tenantId, ex);
        }
    }

    private void recordUpgradeMetric(String from, String to, String outcome) {
        meterRegistry.counter("verse.tenant.plan.upgrade.total",
                "from", from == null ? "UNKNOWN" : from,
                "to", to == null ? "UNKNOWN" : to,
                "outcome", outcome).increment();
    }
}
