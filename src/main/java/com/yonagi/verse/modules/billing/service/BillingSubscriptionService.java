package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingMoneyConverter;
import com.yonagi.verse.modules.billing.domain.BillingPricingPolicy;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionStatus;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingPromoUsageMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.web.dto.BillingPortalSessionRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCancelReqDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCurrentRespDTO;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 租户月付自动续费订阅管理用例服务（查询当前订阅与 88 折资格、平台侧关闭自动续费、签发原签约本人 Stripe Portal 链接）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingSubscriptionService {

    private static final String TENANT_TYPE_PERSONAL = "PERSONAL";
    private static final Duration CANCEL_DEBOUNCE = Duration.ofSeconds(5);

    private final BillingProperties properties;
    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingPromoUsageMapper promoUsageMapper;
    private final BillingSubscriptionTxService subscriptionTxService;
    private final BillingRemoteUnbindExecutor remoteUnbindExecutor;
    private final BillingGatewayRegistry gatewayRegistry;
    private final TenantAccessPort tenantAccess;
    private final TenantPlanFulfillmentPort tenantFulfillmentPort;
    private final UserDirectoryPort userDirectory;
    private final StringRedisTemplate stringRedisTemplate;

    /** 查询当前团队租户的自动续费订阅状态及各档位首月 88 折资格（显式不缓存，优先返回 ACTIVE/PAST_DUE 防升级中 PENDING_SIGN 遮蔽，I-10）。 */
    public BillingSubscriptionCurrentRespDTO getCurrentSubscription(UserContext actor) {
        Long tenantId = requireTeamAdminTenant(actor);
        BillingSubscriptionDO sub = resolveVisibleSubscription(tenantId);
        Map<String, BillingSubscriptionCurrentRespDTO.TierDiscountEligibilityDTO> eligibility =
                buildFirstMonthDiscountEligibility(tenantId);
        return toRespDto(sub, actor.getUserId(), eligibility);
    }

    /** 供 OpenAPI 使用的无状态团队自动续费订阅只读查询（不依赖 currentTenantId，个人租户统一返 404）。 */
    public BillingSubscriptionCurrentRespDTO getCurrentSubscriptionForOpenApi(Long userId, Long tenantId) {
        TenantAccessPort.TenantSnapshot tenant = tenantAccess.requireMember(userId, tenantId);
        tenantAccess.requireAdmin(userId, tenantId);
        if (TENANT_TYPE_PERSONAL.equals(tenant.type())) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_SUBSCRIPTION_NOT_FOUND);
        }
        BillingSubscriptionDO sub = resolveVisibleSubscription(tenantId);
        Map<String, BillingSubscriptionCurrentRespDTO.TierDiscountEligibilityDTO> eligibility =
                buildFirstMonthDiscountEligibility(tenantId);
        return toRespDto(sub, userId, eligibility);
    }

    /** 团队管理员在平台侧主动关闭自动续费订阅（先校验参数再防抖 + 事务内加锁冻结 + 事务外异常隔离远程解约）。 */
    public BillingSubscriptionCurrentRespDTO cancelSubscription(UserContext actor,
                                                                BillingSubscriptionCancelReqDTO request) {
        Long tenantId = requireTeamAdminTenant(actor);
        if (request == null || !hasText(request.getSubscriptionNo())) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
        }
        String subNo = request.getSubscriptionNo().trim();
        enforceCancelDebounce(tenantId, subNo);

        BillingSubscriptionTxService.CancelResult result =
                subscriptionTxService.cancelByPlatformAdminTx(tenantId, subNo);
        if (result.shouldClearTenantGrace()) {
            try {
                tenantFulfillmentPort.updatePlanGraceUntil(tenantId, null);
            } catch (RuntimeException ex) {
                log.warn("billing_sub_cancel_clear_grace_failed tenantId={} subNo={}", tenantId, subNo, ex);
            }
        }
        if (result.needsRemoteUnbind() && result.subscription() != null) {
            try {
                remoteUnbindExecutor.executeUnbindBySubscriptionNo(result.subscription().getSubscriptionNo());
            } catch (RuntimeException ex) {
                log.warn("billing_sub_cancel_remote_unbind_failed tenantId={} subNo={}", tenantId, subNo, ex);
            }
        }
        Map<String, BillingSubscriptionCurrentRespDTO.TierDiscountEligibilityDTO> eligibility =
                buildFirstMonthDiscountEligibility(tenantId);
        BillingSubscriptionDO latest = resolveVisibleSubscription(tenantId);
        return toRespDto(latest == null ? result.subscription() : latest, actor.getUserId(), eligibility);
    }

    /**
     * 签发 Stripe 托管 Customer Portal 跳转链接：
     * 严格校验当前租户存在有效 Stripe 订阅且操作人必须是原签约人本人（杜绝跨管理员查看/盗刷他人个人卡）。
     */
    public BillingPortalSessionRespDTO createPortalSession(UserContext actor) {
        Long tenantId = requireTeamAdminTenant(actor);
        BillingSubscriptionDO sub = resolveVisibleSubscription(tenantId);
        if (sub == null || !PaymentProviderType.STRIPE.name().equals(sub.getProvider())
                || !hasText(sub.getProviderCustomerId())) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED);
        }
        BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());
        if (status != BillingSubscriptionStatus.ACTIVE
                && status != BillingSubscriptionStatus.PAST_DUE
                && status != BillingSubscriptionStatus.CANCELED_AT_PERIOD_END) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED);
        }
        // P0 卡片隐私防线：仅允许原签约管理员本人打开 Stripe Customer Portal。
        if (!Objects.equals(actor.getUserId(), sub.getSubscriberUserId())) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED);
        }

        enforcePortalRateLimit(tenantId);
        RecurringPaymentGateway gateway = gatewayRegistry.findRecurringSettlementGateway(PaymentProviderType.STRIPE);
        if (gateway == null || !gateway.supportsCustomerPortal()) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED);
        }
        String returnBase = BillingProperties.normalizeHttpBaseUrl(
                properties.getReturnBaseUrl(), "verse.billing.return-base-url");
        String returnUrl = returnBase + "/tenants";
        String portalUrl = gateway.createCustomerPortalUrl(sub.getProviderCustomerId(), returnUrl);

        BillingPortalSessionRespDTO resp = new BillingPortalSessionRespDTO();
        resp.setPortalUrl(portalUrl);
        return resp;
    }

    private BillingSubscriptionCurrentRespDTO toRespDto(
            BillingSubscriptionDO sub,
            Long actorUserId,
            Map<String, BillingSubscriptionCurrentRespDTO.TierDiscountEligibilityDTO> eligibility) {
        BillingSubscriptionCurrentRespDTO dto = new BillingSubscriptionCurrentRespDTO();
        dto.setFirstMonthDiscountEligibility(eligibility);
        if (sub == null) {
            dto.setHasSubscription(false);
            dto.setCanCancel(false);
            dto.setCanOpenPortal(false);
            return dto;
        }
        dto.setHasSubscription(true);
        dto.setSubscriptionNo(sub.getSubscriptionNo());
        dto.setStatus(sub.getStatus());
        dto.setProvider(sub.getProvider());
        dto.setCurrency(sub.getCurrency());
        dto.setPlanTier(sub.getPlanTier());
        dto.setRecurringAmountMinor(sub.getRecurringAmountMinor());
        dto.setRecurringDisplayAmount(sub.getRecurringAmountMinor() == null || sub.getRecurringAmountMinor() <= 0L
                ? "0.00" : BillingMoneyConverter.minorToMajorString(sub.getRecurringAmountMinor()));
        dto.setFirstMonthDiscounted(Integer.valueOf(1).equals(sub.getFirstMonthDiscounted()));
        dto.setBillingAnchorDay(sub.getBillingAnchorDay());
        dto.setCycleSeq(sub.getCycleSeq());
        dto.setNextBillingAt(formatTime(sub.getNextBillingAt()));
        dto.setCurrentPeriodEnd(formatTime(sub.getCurrentPeriodEnd()));
        dto.setGraceUntil(formatTime(sub.getGraceUntil()));
        dto.setRenewalAttemptCount(sub.getRenewalAttemptCount());
        dto.setCancelSource(sub.getCancelSource());
        dto.setCanceledAt(formatTime(sub.getCanceledAt()));
        dto.setSubscriberDisplayName(resolveSubscriberDisplayName(sub.getSubscriberUserId()));

        BillingSubscriptionStatus status = BillingSubscriptionStatus.fromCode(sub.getStatus());
        // B-03：PENDING_SIGN 不允许走订阅解绑接口，需通过支付订单列表取消首单同步关闭收银会话。
        boolean canCancel = status == BillingSubscriptionStatus.ACTIVE || status == BillingSubscriptionStatus.PAST_DUE;
        dto.setCanCancel(canCancel);

        boolean portalEligibleState = status == BillingSubscriptionStatus.ACTIVE
                || status == BillingSubscriptionStatus.PAST_DUE
                || status == BillingSubscriptionStatus.CANCELED_AT_PERIOD_END;
        boolean canOpenPortal = portalEligibleState
                && PaymentProviderType.STRIPE.name().equals(sub.getProvider())
                && hasText(sub.getProviderCustomerId())
                && Objects.equals(actorUserId, sub.getSubscriberUserId());
        dto.setCanOpenPortal(canOpenPortal);
        return dto;
    }

    private Map<String, BillingSubscriptionCurrentRespDTO.TierDiscountEligibilityDTO> buildFirstMonthDiscountEligibility(
            Long tenantId) {
        List<String> usedList = promoUsageMapper.selectUsedTiersByTenantAndPromo(
                tenantId, BillingPricingPolicy.PROMO_AUTO_RENEW_FIRST_MONTH_88);
        Set<String> usedTiers = usedList == null ? Set.of() : new HashSet<>(usedList);

        Map<String, BillingSubscriptionCurrentRespDTO.TierDiscountEligibilityDTO> map = new LinkedHashMap<>();
        for (TenantPlanTier tier : List.of(TenantPlanTier.STANDARD, TenantPlanTier.PREMIUM)) {
            BillingSubscriptionCurrentRespDTO.TierDiscountEligibilityDTO item =
                    new BillingSubscriptionCurrentRespDTO.TierDiscountEligibilityDTO();
            item.setEligible(!usedTiers.contains(tier.name()));
            item.setCnyDiscountDisplayAmount(BillingMoneyConverter.minorToMajorString(
                    BillingPricingPolicy.resolveFirstMonthAutoRenewMinor(tier, BillingCurrency.CNY)));
            item.setUsdDiscountDisplayAmount(BillingMoneyConverter.minorToMajorString(
                    BillingPricingPolicy.resolveFirstMonthAutoRenewMinor(tier, BillingCurrency.USD)));
            map.put(tier.name(), item);
        }
        return map;
    }

    private BillingSubscriptionDO resolveVisibleSubscription(Long tenantId) {
        BillingSubscriptionDO active = subscriptionMapper.selectActiveByTenant(tenantId);
        if (active != null) {
            return active;
        }
        return subscriptionMapper.selectLatestVisibleByTenant(tenantId);
    }

    private String resolveSubscriberDisplayName(Long subscriberUserId) {
        if (subscriberUserId == null) {
            return null;
        }
        return userDirectory.findActiveUser(subscriberUserId)
                .map(UserDirectoryPort.UserProfileView::displayName)
                .orElse("已注销管理员");
    }

    private Long requireTeamAdminTenant(UserContext actor) {
        if (actor == null || actor.getUserId() == null || actor.getCurrentTenantId() == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
        }
        Long tenantId = actor.getCurrentTenantId();
        TenantAccessPort.TenantSnapshot tenant = tenantAccess.requireContext(actor, tenantId);
        tenantAccess.requireAdmin(actor.getUserId(), tenantId);
        if (TENANT_TYPE_PERSONAL.equals(tenant.type())) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_SUBSCRIPTION_NOT_FOUND);
        }
        return tenantId;
    }

    private void enforceCancelDebounce(Long tenantId, String subscriptionNo) {
        String key = RedisKeyConstant.BILLING_SUBSCRIPTION_CANCEL_RATE_LIMIT_KEY + tenantId + ":" + subscriptionNo;
        try {
            Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, "1", CANCEL_DEBOUNCE);
            if (Boolean.FALSE.equals(acquired)) {
                throw new ClientException(BillingErrorCodeEnum.BILLING_RATE_LIMITED);
            }
        } catch (ClientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("billing_sub_cancel_debounce_redis_degraded tenantId={} type={}",
                    tenantId, ex.getClass().getSimpleName());
        }
    }

    private void enforcePortalRateLimit(Long tenantId) {
        int limit = Math.max(1, properties.getAutoRenew().getPortalStartsPerMinute());
        // I-10：采用分钟分桶键 + 2 分钟过期，即使单次 expire 异常也会自然跨分钟滚动，杜绝永久无 TTL 锁死。
        long minuteBucket = System.currentTimeMillis() / 60_000L;
        String key = RedisKeyConstant.BILLING_PORTAL_RATE_LIMIT_KEY + tenantId + ":" + minuteBucket;
        try {
            Long count = stringRedisTemplate.opsForValue().increment(key);
            if (count != null && count == 1L) {
                stringRedisTemplate.expire(key, Duration.ofMinutes(2));
            }
            if (count != null && count > limit) {
                throw new ClientException(BillingErrorCodeEnum.BILLING_RATE_LIMITED);
            }
        } catch (ClientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("billing_sub_portal_rate_limit_redis_degraded tenantId={} type={}",
                    tenantId, ex.getClass().getSimpleName());
        }
    }

    private static String formatTime(LocalDateTime time) {
        return time == null ? null : time.toString();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
