package com.yonagi.verse.modules.tenant.api;

import java.util.Set;

/** 首批租户动态事件目录及其详情白名单。 */
public enum TenantActivityType {
    ACTIVITY_RECORDING_ENABLED(TenantActivityCategory.TENANT, Set.of("changedFields")),
    ACTIVITY_RECORDING_DISABLED(TenantActivityCategory.TENANT, Set.of("changedFields")),
    TENANT_SETTINGS_UPDATED(TenantActivityCategory.TENANT, Set.of("changedFields")),
    TENANT_PROFILE_UPDATED(TenantActivityCategory.TENANT, Set.of("changedFields")),
    TENANT_PLAN_UPGRADED(TenantActivityCategory.TENANT,
            Set.of("oldPlan", "newPlan", "billingCycle", "orderNo", "planExpireAt")),
    TENANT_PLAN_RENEWED(TenantActivityCategory.TENANT,
            Set.of("plan", "billingCycle", "orderNo", "planExpireAt")),
    TENANT_PLAN_DOWNGRADED(TenantActivityCategory.TENANT,
            Set.of("oldPlan", "newPlan", "planExpireAt", "reason")),
    TENANT_AUTO_RENEW_ENABLED(TenantActivityCategory.TENANT,
            Set.of("plan", "provider", "subscriptionNo", "planExpireAt")),
    TENANT_AUTO_RENEW_DISABLED(TenantActivityCategory.TENANT,
            Set.of("plan", "provider", "subscriptionNo", "reason")),
    TENANT_AUTO_RENEW_PAYMENT_FAILED(TenantActivityCategory.TENANT,
            Set.of("plan", "provider", "subscriptionNo", "reason", "retryAt")),
    TENANT_DISABLED(TenantActivityCategory.TENANT, Set.of()),
    MEMBER_JOINED(TenantActivityCategory.MEMBER, Set.of("joinSource")),
    MEMBER_LEFT(TenantActivityCategory.MEMBER, Set.of()),
    MEMBER_REMOVED(TenantActivityCategory.MEMBER, Set.of()),
    MEMBER_ROLE_CHANGED(TenantActivityCategory.MEMBER, Set.of("oldRole", "newRole")),
    JOIN_REQUEST_REJECTED(TenantActivityCategory.MEMBER, Set.of()),
    INVITE_ENABLED(TenantActivityCategory.INVITE, Set.of("status", "expiresAt")),
    INVITE_DISABLED(TenantActivityCategory.INVITE, Set.of("status", "expiresAt")),
    TENANT_COST_LIMIT_REACHED(TenantActivityCategory.TENANT, Set.of("period", "periodStart", "periodEnd", "triggeredAt", "retryAt")),
    LLM_COST_LIMIT_REACHED(TenantActivityCategory.LLM_SERVICE, Set.of("period", "periodStart", "periodEnd", "triggeredAt", "retryAt")),
    LLM_SERVICE_CREATED(TenantActivityCategory.LLM_SERVICE, Set.of("provider", "modelName")),
    LLM_SERVICE_UPDATED(TenantActivityCategory.LLM_SERVICE, Set.of("changedFields", "credentialChanged")),
    LLM_SERVICE_ENABLED(TenantActivityCategory.LLM_SERVICE, Set.of()),
    LLM_SERVICE_DISABLED(TenantActivityCategory.LLM_SERVICE, Set.of()),
    LLM_SERVICE_REMOVED(TenantActivityCategory.LLM_SERVICE, Set.of()),
    LLM_ROUTING_POLICY_UPDATED(TenantActivityCategory.LLM_SERVICE, Set.of("changedFields")),
    LLM_SERVICE_ROUTE_PROFILE_UPDATED(TenantActivityCategory.LLM_SERVICE, Set.of("changedFields")),
    LLM_ROUTING_GROUP_CREATED(TenantActivityCategory.LLM_SERVICE, Set.of("routeAlias", "displayName", "modelCount")),
    LLM_ROUTING_GROUP_UPDATED(TenantActivityCategory.LLM_SERVICE, Set.of("routeAlias", "changedFields")),
    LLM_ROUTING_GROUP_DELETED(TenantActivityCategory.LLM_SERVICE, Set.of("routeAlias", "displayName"));

    private final TenantActivityCategory category;
    private final Set<String> allowedDetailKeys;

    TenantActivityType(TenantActivityCategory category, Set<String> allowedDetailKeys) {
        this.category = category;
        this.allowedDetailKeys = allowedDetailKeys;
    }

    public TenantActivityCategory category() { return category; }
    public Set<String> allowedDetailKeys() { return allowedDetailKeys; }

    /** 系统态动态事件白名单（发布端与消费端共享，防止非法类型进入 Outbox 后反复死信）。 */
    public static final Set<TenantActivityType> ALLOWED_SYSTEM_TYPES = Set.of(
            LLM_COST_LIMIT_REACHED,
            TENANT_COST_LIMIT_REACHED,
            TENANT_PLAN_DOWNGRADED,
            TENANT_AUTO_RENEW_ENABLED,
            TENANT_AUTO_RENEW_DISABLED,
            TENANT_AUTO_RENEW_PAYMENT_FAILED);

    /** 判断当前动态类型是否允许以系统身份（SYSTEM）发布与落库。 */
    public boolean isAllowedSystemActivity() {
        return ALLOWED_SYSTEM_TYPES.contains(this);
    }
}
