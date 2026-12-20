package com.yonagi.verse.modules.billing.infra.adapter;

import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.tenant.api.TenantPlanDowngradeGuardPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanSubscriptionReadPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 计费订阅域对租户域暴露的纯只读守卫与订阅活跃态查询适配器。
 *
 * <p>严格不执行任何跨模块写事务：
 * <ul>
 *     <li>若存在在途自动续费订单（INIT / PENDING / PAID），返回 {@code DEFER}；</li>
 *     <li>若存在 {@code PAST_DUE} 订阅且宽限期未截止，但租户 {@code plan_grace_until} 缺失或落后，返回 {@code SYNC_GRACE_UNTIL}；</li>
 *     <li>若存在 {@code ACTIVE} 订阅且周期未过或处于 24h 渠道滞留缓冲内，返回 {@code SYNC_EXPIRE_AT} 或 {@code DEFER}；</li>
 *     <li>若 {@code ACTIVE} 订阅超过 {@code current_period_end + 24h} 仍无在途扣款，打 {@code ERROR} 告警并放行 {@code ALLOW}，
 *     防止外部失联导致租户永久免费白嫖不降级。</li>
 * </ul></p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BillingSubscriptionDowngradeGuardAdapter
        implements TenantPlanDowngradeGuardPort, TenantPlanSubscriptionReadPort {

    private static final java.time.ZoneId SHANGHAI = java.time.ZoneId.of("Asia/Shanghai");
    private static final long ACTIVE_DRIFT_CEILING_HOURS = 24L;

    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingOrderMapper orderMapper;

    @Override
    public boolean hasActiveAutoRenewal(Long tenantId) {
        if (tenantId == null) {
            return false;
        }
        BillingSubscriptionDO active = subscriptionMapper.selectActiveByTenant(tenantId);
        return active != null && BillingSubscriptionStatus.ACTIVE.name().equals(active.getStatus());
    }

    @Override
    public boolean hasPastDueAutoRenewal(Long tenantId) {
        if (tenantId == null) {
            return false;
        }
        BillingSubscriptionDO active = subscriptionMapper.selectActiveByTenant(tenantId);
        return active != null && BillingSubscriptionStatus.PAST_DUE.name().equals(active.getStatus());
    }

    @Override
    public DowngradeDecision evaluateDowngrade(Long tenantId,
                                               LocalDateTime currentExpireAt,
                                               LocalDateTime currentGraceUntil,
                                               LocalDateTime now) {
        if (tenantId == null) {
            return DowngradeDecision.allow("NULL_TENANT");
        }
        LocalDateTime effectiveNow = now == null ? LocalDateTime.now(SHANGHAI) : now;

        int inFlightCount = orderMapper.countInFlightAutoRenewByTenant(tenantId);
        if (inFlightCount > 0) {
            return DowngradeDecision.defer("IN_FLIGHT_AUTO_RENEW_ORDER");
        }

        BillingSubscriptionDO activeSub = subscriptionMapper.selectActiveByTenant(tenantId);
        if (activeSub == null) {
            return DowngradeDecision.allow("NO_ACTIVE_SUBSCRIPTION");
        }

        BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(activeSub.getStatus());
        if (status == BillingSubscriptionStatus.PAST_DUE) {
            LocalDateTime subGrace = activeSub.getGraceUntil();
            if (subGrace != null && subGrace.isAfter(effectiveNow)) {
                if (currentGraceUntil == null || currentGraceUntil.isBefore(subGrace)) {
                    return DowngradeDecision.syncGraceUntil(subGrace, "SUBSCRIPTION_PAST_DUE_GRACE_SYNC");
                }
                return DowngradeDecision.defer("SUBSCRIPTION_IN_GRACE_PERIOD");
            }
            // 宽限期已过且无在途单：允许降级。
            return DowngradeDecision.allow("PAST_DUE_GRACE_EXPIRED");
        }

        if (status == BillingSubscriptionStatus.ACTIVE) {
            LocalDateTime periodEnd = activeSub.getCurrentPeriodEnd();
            if (periodEnd != null) {
                if (periodEnd.isAfter(effectiveNow)
                        && (currentExpireAt == null || currentExpireAt.isBefore(periodEnd))) {
                    return DowngradeDecision.syncExpireAt(periodEnd, "SUBSCRIPTION_PERIOD_END_SYNC");
                }
                LocalDateTime driftCeiling = periodEnd.plusHours(ACTIVE_DRIFT_CEILING_HOURS);
                if (effectiveNow.isBefore(driftCeiling)) {
                    return DowngradeDecision.defer("ACTIVE_SUBSCRIPTION_WITHIN_24H_BUFFER");
                }
                // 超过 24 小时仍无在途单与渠道回调：打 ERROR 告警并放行降级，杜绝永久不降级漏洞。
                log.error("billing_downgrade_guard_active_sub_drift_exceeded tenantId={} subNo={} provider={} "
                                + "currentPeriodEnd={} now={}",
                        tenantId, activeSub.getSubscriptionNo(), activeSub.getProvider(), periodEnd, effectiveNow);
                return DowngradeDecision.allow("ACTIVE_SUBSCRIPTION_DRIFT_CEILING_EXCEEDED");
            }
            return DowngradeDecision.defer("ACTIVE_SUBSCRIPTION_PENDING_PERIOD_SYNC");
        }

        return DowngradeDecision.allow("SUBSCRIPTION_NOT_BLOCKING");
    }
}
