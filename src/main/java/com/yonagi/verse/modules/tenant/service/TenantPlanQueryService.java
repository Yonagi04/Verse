package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanCheckoutCapabilityPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanSubscriptionReadPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.api.TenantQuotaResource;
import com.yonagi.verse.modules.tenant.api.TenantQuotaUsageContributor;
import com.yonagi.verse.modules.tenant.infra.config.TenantPlanProperties;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanRespDTO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 租户方案与实时配额水位查询用例。
 *
 * <p>低频控制面读取，显式不缓存：每次直接汇总主库权威套餐与实时资源计数，
 * 保证在线升级与测试环境直接改库降级均 0 延迟可见。</p>
 */
@Service
public class TenantPlanQueryService {

    private static final List<String> PERIOD_ORDER = List.of("DAY", "WEEK", "MONTH");
    private static final List<String> CHANNEL_ORDER = List.of("IN_APP", "EMAIL", "SMS");

    private final TenantAccessPolicy tenantAccess;
    private final UserTenantService userTenantService;
    private final List<TenantQuotaUsageContributor> usageContributors;
    private final TenantPlanProperties planProperties;
    private final List<TenantPlanCheckoutCapabilityPort> checkoutCapabilities;
    private final List<TenantPlanSubscriptionReadPort> subscriptionReaders;

    /** 兼容既有单测与无支付模块装配的 4 参构造器。 */
    public TenantPlanQueryService(TenantAccessPolicy tenantAccess,
                                  UserTenantService userTenantService,
                                  List<TenantQuotaUsageContributor> usageContributors,
                                  TenantPlanProperties planProperties) {
        this(tenantAccess, userTenantService, usageContributors, planProperties, List.of(), List.of());
    }

    /** 兼容既有 5 参单测构造器。 */
    public TenantPlanQueryService(TenantAccessPolicy tenantAccess,
                                  UserTenantService userTenantService,
                                  List<TenantQuotaUsageContributor> usageContributors,
                                  TenantPlanProperties planProperties,
                                  List<TenantPlanCheckoutCapabilityPort> checkoutCapabilities) {
        this(tenantAccess, userTenantService, usageContributors, planProperties, checkoutCapabilities, List.of());
    }

    /** Spring 主构造器，自动发现支付收银与自动续费只读 SPI 实现。 */
    @Autowired
    public TenantPlanQueryService(TenantAccessPolicy tenantAccess,
                                  UserTenantService userTenantService,
                                  List<TenantQuotaUsageContributor> usageContributors,
                                  TenantPlanProperties planProperties,
                                  List<TenantPlanCheckoutCapabilityPort> checkoutCapabilities,
                                  List<TenantPlanSubscriptionReadPort> subscriptionReaders) {
        this.tenantAccess = tenantAccess;
        this.userTenantService = userTenantService;
        this.usageContributors = usageContributors == null ? List.of() : usageContributors;
        this.planProperties = planProperties;
        this.checkoutCapabilities = checkoutCapabilities == null ? List.of() : checkoutCapabilities;
        this.subscriptionReaders = subscriptionReaders == null ? List.of() : subscriptionReaders;
    }

    /** 查询指定租户当前方案、实时配额水位、软超限诊断与三档目录。 */
    public TenantPlanRespDTO getTenantPlan(Long userId, Long tenantId) {
        UserTenantDO membership = tenantAccess.membership(userId, tenantId);
        TenantDO tenant = tenantAccess.activeTenant(tenantId);
        return assemble(tenant, membership.getRole(), userId);
    }

    /** 供升级完成后复用同一组装逻辑返回最新方案视图。 */
    public TenantPlanRespDTO assemble(TenantDO tenant, String role, Long userId) {
        TenantPlanTier tier = TenantPlanPolicy.effectiveTier(tenant.getType(), tenant.getPlanTier());
        TenantPlanEntitlement entitlement = TenantPlanPolicy.resolve(tenant.getType(), tier);
        boolean paymentCheckoutEnabled = isPaymentCheckoutEnabled();
        boolean directUpgradeEnabled = planProperties.isDirectUpgradeEnabled();
        boolean isTeamAdmin = !"PERSONAL".equals(tenant.getType()) && RoleEnum.valueOf(role).isAdmin();

        TenantPlanRespDTO resp = new TenantPlanRespDTO();
        resp.setTenantId(String.valueOf(tenant.getTenantId()));
        resp.setTenantName(tenant.getName());
        resp.setTenantType(tenant.getType());
        resp.setRole(role);
        resp.setPlanTier(tier.name());
        resp.setPlanDisplayName(tier.displayName());
        resp.setPlanVersion(String.valueOf(tenant.getPlanVersion() == null ? 0L : tenant.getPlanVersion()));
        resp.setPlanUpdatedAt(tenant.getPlanUpdatedAt() == null ? null : tenant.getPlanUpdatedAt().toString());
        resp.setPlanExpireAt(tenant.getPlanExpireAt() == null ? null : tenant.getPlanExpireAt().toString());
        resp.setPlanGraceUntil(tenant.getPlanGraceUntil() == null ? null : tenant.getPlanGraceUntil().toString());
        boolean autoRenewActive = !"PERSONAL".equals(tenant.getType()) && tier != TenantPlanTier.FREE
                && hasActiveAutoRenewal(tenant.getTenantId());
        resp.setAutoRenewActive(autoRenewActive);
        resp.setPaymentCheckoutEnabled(paymentCheckoutEnabled);
        resp.setDirectUpgradeEnabled(directUpgradeEnabled);

        String disabledReason = resolveUpgradeDisabledReason(
                tenant.getType(), role, tier, directUpgradeEnabled, paymentCheckoutEnabled);
        resp.setCanUpgrade(disabledReason == null);
        resp.setCanRenew(isTeamAdmin && tier != TenantPlanTier.FREE && paymentCheckoutEnabled && !autoRenewActive);
        resp.setUpgradeDisabledReason(disabledReason);
        resp.setEntitlement(toEntitlementDto(entitlement));

        TenantPlanRespDTO.UsageDTO usage = collectUsage(tenant.getTenantId(), userId);
        resp.setUsage(usage);
        resp.setSoftLockedItems(detectSoftLockedItems(entitlement, usage));
        resp.setCatalog(buildCatalog());
        return resp;
    }

    private boolean isPaymentCheckoutEnabled() {
        for (TenantPlanCheckoutCapabilityPort port : checkoutCapabilities) {
            if (port != null && port.isPaymentCheckoutEnabled()) {
                return true;
            }
        }
        return false;
    }

    private boolean hasActiveAutoRenewal(Long tenantId) {
        for (TenantPlanSubscriptionReadPort reader : subscriptionReaders) {
            if (reader != null && reader.hasActiveAutoRenewal(tenantId)) {
                return true;
            }
        }
        return false;
    }

    private String resolveUpgradeDisabledReason(String tenantType,
                                                String role,
                                                TenantPlanTier tier,
                                                boolean directUpgradeEnabled,
                                                boolean paymentCheckoutEnabled) {
        if ("PERSONAL".equals(tenantType)) {
            return "PERSONAL_TENANT";
        }
        if (tier == TenantPlanTier.PREMIUM) {
            return "ALREADY_HIGHEST";
        }
        if (!RoleEnum.valueOf(role).isAdmin()) {
            return "ROLE_NOT_ADMIN";
        }
        if (!directUpgradeEnabled && !paymentCheckoutEnabled) {
            return "DIRECT_UPGRADE_DISABLED";
        }
        return null;
    }

    private TenantPlanRespDTO.UsageDTO collectUsage(Long tenantId, Long userId) {
        Map<TenantQuotaResource, Long> contributed = new EnumMap<>(TenantQuotaResource.class);
        for (TenantQuotaUsageContributor contributor : usageContributors) {
            contributed.put(contributor.resource(), Math.max(0L, contributor.countUsage(tenantId, userId)));
        }
        TenantPlanRespDTO.UsageDTO usage = new TenantPlanRespDTO.UsageDTO();
        usage.setMemberCount(userTenantService.countActiveMembers(tenantId));
        usage.setAdminCount(userTenantService.countActiveAdmins(tenantId));
        usage.setLlmServiceCount(contributed.getOrDefault(TenantQuotaResource.LLM_SERVICE, 0L));
        usage.setActiveApiKeyCount(contributed.getOrDefault(TenantQuotaResource.API_KEY, 0L));
        usage.setPlaygroundPresetCount(contributed.getOrDefault(TenantQuotaResource.PLAYGROUND_PRESET, 0L));
        usage.setCustomRouteGroupCount(contributed.getOrDefault(TenantQuotaResource.ROUTE_GROUP, 0L));
        return usage;
    }

    private List<TenantPlanRespDTO.SoftLockedItemDTO> detectSoftLockedItems(
            TenantPlanEntitlement entitlement, TenantPlanRespDTO.UsageDTO usage) {
        List<TenantPlanRespDTO.SoftLockedItemDTO> items = new ArrayList<>();
        addIfExceeded(items, "MEMBERS", "活跃成员", usage.getMemberCount(), entitlement.maxMembers());
        if (entitlement.maxAdmins() != null) {
            addIfExceeded(items, "ADMINS", "管理员", usage.getAdminCount(), entitlement.maxAdmins());
        }
        addIfExceeded(items, "LLM_SERVICES", "LLM 服务", usage.getLlmServiceCount(), entitlement.maxLlmServices());
        addIfExceeded(items, "API_KEYS", "活跃 API Key", usage.getActiveApiKeyCount(), entitlement.maxApiKeys());
        addIfExceeded(items, "PLAYGROUND_PRESETS", "PlayGround 预设",
                usage.getPlaygroundPresetCount(), entitlement.playgroundMaxPresetsPerMember());
        addIfExceeded(items, "ROUTE_GROUPS", "自定义路由组",
                usage.getCustomRouteGroupCount(), entitlement.maxCustomRouteGroups());
        return items;
    }

    private void addIfExceeded(List<TenantPlanRespDTO.SoftLockedItemDTO> items,
                               String resource, String label, Long used, int limit) {
        if (used != null && used > limit) {
            TenantPlanRespDTO.SoftLockedItemDTO item = new TenantPlanRespDTO.SoftLockedItemDTO();
            item.setResource(resource);
            item.setLabel(label);
            item.setUsed(used);
            item.setLimit(limit);
            items.add(item);
        }
    }

    private List<TenantPlanRespDTO.CatalogItemDTO> buildCatalog() {
        return TenantPlanPolicy.catalog().stream().map(entry -> {
            TenantPlanRespDTO.CatalogItemDTO dto = new TenantPlanRespDTO.CatalogItemDTO();
            dto.setTier(entry.tier().name());
            dto.setDisplayName(entry.displayName());
            dto.setTagline(entry.tagline());
            dto.setMonthlyPriceYuan(entry.monthlyPriceYuan());
            dto.setYearlyMonthlyPriceYuan(entry.yearlyMonthlyPriceYuan());
            dto.setYearlyTotalPriceYuan(entry.yearlyTotalPriceYuan());
            dto.setRecommended(entry.recommended());
            dto.setEntitlement(toEntitlementDto(entry.entitlement()));
            return dto;
        }).toList();
    }

    private TenantPlanRespDTO.EntitlementDTO toEntitlementDto(TenantPlanEntitlement src) {
        TenantPlanRespDTO.EntitlementDTO dto = new TenantPlanRespDTO.EntitlementDTO();
        dto.setMaxMembers(src.maxMembers());
        dto.setMaxAdmins(src.maxAdmins());
        dto.setJoinApprovalEnabled(src.joinApprovalEnabled());
        dto.setMaxInviteCodesPerDay(src.maxInviteCodesPerDay());
        dto.setMaxNotificationsPerDay(src.maxNotificationsPerDay());
        dto.setActivityRecordingEnabled(src.activityRecordingEnabled());
        dto.setActivityRetentionDays(src.activityRetentionDays());
        dto.setCustomLogoEnabled(src.customLogoEnabled());
        dto.setCustomBannerEnabled(src.customBannerEnabled());
        dto.setMaxLlmServices(src.maxLlmServices());
        dto.setMultimodalEnabled(src.multimodalEnabled());
        dto.setMaxMediaBytes(src.maxMediaBytes());
        dto.setMaxImageJsonBytes(src.maxImageJsonBytes());
        dto.setOpenRouterRerankEnabled(src.openRouterRerankEnabled());
        dto.setEnterpriseCloudProtocolEnabled(src.enterpriseCloudProtocolEnabled());
        dto.setFallbackEnabled(src.fallbackEnabled());
        dto.setPeakPricingEnabled(src.peakPricingEnabled());
        dto.setSmartRoutingEnabled(src.smartRoutingEnabled());
        dto.setMaxCustomRouteGroups(src.maxCustomRouteGroups());
        dto.setMaxApiKeys(src.maxApiKeys());
        dto.setMaxRpm(src.maxRpm());
        dto.setMaxTpm(src.maxTpm());
        dto.setModelRateLimitEnabled(src.modelRateLimitEnabled());
        dto.setTenantCostLimitEnabled(src.tenantCostLimitEnabled());
        dto.setAllowedTenantCostPeriods(PERIOD_ORDER.stream()
                .filter(src.allowedTenantCostPeriods()::contains).toList());
        dto.setExternalAlertEnabled(src.externalAlertEnabled());
        dto.setAllowedAlertChannels(CHANNEL_ORDER.stream()
                .filter(src.allowedAlertChannels()::contains).toList());
        dto.setReconciliationEnabled(src.reconciliationEnabled());
        dto.setReconciliationSmsEnabled(src.reconciliationSmsEnabled());
        dto.setReconciliationRetentionDays(src.reconciliationRetentionDays());
        dto.setUsageMaxRangeDays(src.usageMaxRangeDays());
        dto.setUsageAllGranularitiesEnabled(src.usageAllGranularitiesEnabled());
        dto.setUsageSummaryExportEnabled(src.usageSummaryExportEnabled());
        dto.setUsageRawExportEnabled(src.usageRawExportEnabled());
        dto.setAuditEnabled(src.auditEnabled());
        dto.setAuditRetentionDays(src.auditRetentionDays());
        dto.setPlaygroundMaxLanes(src.playgroundMaxLanes());
        dto.setPlaygroundMaxPresetsPerMember(src.playgroundMaxPresetsPerMember());
        dto.setPlaygroundVersionRestoreEnabled(src.playgroundVersionRestoreEnabled());
        dto.setPlaygroundRpm(src.playgroundRpm());
        dto.setPlaygroundRph(src.playgroundRph());
        return dto;
    }
}
