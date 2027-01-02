package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.RouteWeights;
import com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 智能模型路由租户策略解析器与三级开关门控组件。
 *
 * <p>作为租户策略映射的单一权威实现，供数据面路由引擎与控制面管理/查询服务共享：</p>
 * <ol>
 *     <li>一级门控：操作支持校验、平台级总开关与租户套餐权益校验；</li>
 *     <li>二级门控：租户级智能路由功能总开关（默认 {@code auto} 策略行 {@code enabled}）；</li>
 *     <li>三级门控：默认 {@code auto} 组独立开关（{@code defaultGroupEnabled}）与各自定义路由组存在性/启停开关。</li>
 * </ol>
 */
@Component
@RequiredArgsConstructor
public class RoutePolicyResolver {

    private final LlmRoutingProperties properties;
    private final RouteCandidateCacheReader cacheReader;

    /** 返回平台级智能路由总开关当前状态。 */
    public boolean isGlobalEnabled() {
        return properties.isEnabled();
    }

    /** 校验客户端操作是否受智能模型路由支持（仅支持 CHAT_COMPLETIONS 与 RESPONSES）。 */
    public void requireSupportedOperation(ModelOperation operation) {
        if (operation != ModelOperation.CHAT_COMPLETIONS && operation != ModelOperation.RESPONSES) {
            throw new ClientException("智能模型路由当前仅支持 Chat Completions 与 Responses 操作",
                    LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }
    }

    /** 校验平台级智能路由总开关是否开启。 */
    public void requireGlobalEnabled() {
        if (!properties.isEnabled()) {
            throw new ClientException("智能模型路由能力暂不可用，请稍后重试或指定具体模型",
                    LlmForwardErrorCodeEnum.ROUTER_FAILED);
        }
    }

    /** 校验当前租户套餐是否具备智能模型路由权益。 */
    public void requirePlanEntitled(TenantSnapshot tenant) {
        if (tenant == null || !tenant.entitlement().smartRoutingEnabled()) {
            throw new ClientException("当前方案不支持智能模型路由能力，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
    }

    /**
     * 加载租户全量策略快照（默认策略行 + 按别名有序映射的自定义命名路由组），兼容仅桩了 {@code loadPolicy} 的旧单测。
     */
    public TenantPoliciesSnapshot loadTenantPolicies(Long tenantId) {
        RouteCandidateCacheReader.CachedRoutePolicies cached = cacheReader.loadRoutePolicies(tenantId);
        if (cached == null) {
            // 仅当遗留单测未 stub loadRoutePolicies 时兜底走单行 loadPolicy，生产环境始终返回非空 CachedRoutePolicies。
            LlmRoutePolicyDO fallbackDefault = cacheReader.loadPolicy(tenantId);
            return new TenantPoliciesSnapshot(toPolicyConfig(fallbackDefault), Map.of());
        }
        LlmRoutePolicyDO defaultRow = null;
        List<RouteCandidateCacheReader.CachedRouteGroupEntry> customEntries = new ArrayList<>();
        if (cached.entries() != null) {
            for (RouteCandidateCacheReader.CachedRouteGroupEntry entry : cached.entries()) {
                if (entry == null || entry.policy() == null) {
                    continue;
                }
                String alias = normalizeStoredAlias(entry.policy().getRouteAlias());
                if (RouteAliasResolver.AUTO_ALIAS.equals(alias)) {
                    defaultRow = entry.policy();
                } else if (alias != null) {
                    customEntries.add(entry);
                }
            }
        }
        customEntries.sort(Comparator.comparing(e -> normalizeStoredAlias(e.policy().getRouteAlias())));
        Map<String, ResolvedCustomGroup> customByAlias = new LinkedHashMap<>();
        for (RouteCandidateCacheReader.CachedRouteGroupEntry entry : customEntries) {
            RoutePolicyConfig cfg = toPolicyConfig(entry.policy());
            Set<Long> memberIds = entry.memberServiceIds() == null
                    ? Set.of() : Set.copyOf(entry.memberServiceIds());
            customByAlias.put(cfg.routeAlias(), new ResolvedCustomGroup(cfg, memberIds));
        }
        return new TenantPoliciesSnapshot(toPolicyConfig(defaultRow), Collections.unmodifiableMap(customByAlias));
    }

    /** 将持久化默认 {@code auto} 策略解析为生效策略值对象。 */
    public RoutePolicyConfig resolvePolicy(Long tenantId) {
        return loadTenantPolicies(tenantId).defaultPolicy();
    }

    /**
     * 按二级与三级开关门控规则解析本次请求命中的生效目标路由组（不产生指标副作用，供编排器记录并抛异常）。
     */
    public TargetGroupLookup resolveTargetGroup(Long tenantId, RouteAliasResolver.ResolvedRouteRequest resolved) {
        TenantPoliciesSnapshot snapshot = loadTenantPolicies(tenantId);
        RoutePolicyConfig defaultPolicy = snapshot.defaultPolicy();
        // 二级门控：租户智能路由总开关关闭时，默认 auto 与全部自定义命名路由组均不可用。
        if (!defaultPolicy.enabled()) {
            return TargetGroupLookup.rejected(
                    TargetGroupStatus.MASTER_DISABLED,
                    "disabled",
                    defaultPolicy.defaultStrategy().name(),
                    LlmForwardErrorCodeEnum.SMART_ROUTING_DISABLED,
                    null);
        }
        // 三级门控：按请求命中的具体路由组校验独立启停开关。
        if (!resolved.isCustomGroup()) {
            if (!defaultPolicy.defaultGroupEnabled()) {
                return TargetGroupLookup.rejected(
                        TargetGroupStatus.DEFAULT_GROUP_DISABLED,
                        "group_disabled",
                        defaultPolicy.defaultStrategy().name(),
                        LlmForwardErrorCodeEnum.ROUTE_GROUP_DISABLED,
                        "默认 auto 路由组已停用，请启用默认组或改用已启用的自定义路由组");
            }
            return TargetGroupLookup.active(defaultPolicy, null);
        }
        ResolvedCustomGroup custom = snapshot.customGroupsByAlias().get(resolved.targetPolicyAlias());
        if (custom == null) {
            return TargetGroupLookup.rejected(
                    TargetGroupStatus.CUSTOM_GROUP_NOT_FOUND,
                    "group_not_found",
                    "NONE",
                    LlmForwardErrorCodeEnum.ROUTE_GROUP_NOT_FOUND,
                    "自定义路由组不存在：" + resolved.targetPolicyAlias());
        }
        if (!custom.policy().enabled()) {
            return TargetGroupLookup.rejected(
                    TargetGroupStatus.CUSTOM_GROUP_DISABLED,
                    "group_disabled",
                    custom.policy().defaultStrategy().name(),
                    LlmForwardErrorCodeEnum.ROUTE_GROUP_DISABLED,
                    "自定义路由组已停用：" + resolved.targetPolicyAlias());
        }
        return TargetGroupLookup.active(custom.policy(), custom.memberServiceIds());
    }

    /**
     * 为只读 Dry-Run 模拟解析目标路由组（允许模拟停用组以便上线前调试，仅校验自定义组存在性）。
     */
    public TargetGroupResolution resolveForSimulation(Long tenantId, RouteAliasResolver.ResolvedRouteRequest resolved) {
        TenantPoliciesSnapshot snapshot = loadTenantPolicies(tenantId);
        if (resolved.isCustomGroup()) {
            ResolvedCustomGroup group = snapshot.customGroupsByAlias().get(resolved.targetPolicyAlias());
            if (group == null) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_NOT_EXIST);
            }
            return new TargetGroupResolution(group.policy(), group.memberServiceIds());
        }
        return new TargetGroupResolution(snapshot.defaultPolicy(), null);
    }

    /** 将策略 DO 转换为生效不可变策略快照（无行时付费租户默认启用总开关与默认 auto 组）。 */
    public RoutePolicyConfig toPolicyConfig(LlmRoutePolicyDO row) {
        if (row == null) {
            return RoutePolicyConfig.defaultConfig(properties.isDefaultEnabledForPaidTenants());
        }
        String alias = normalizeStoredAlias(row.getRouteAlias());
        if (alias == null) {
            alias = RouteAliasResolver.AUTO_ALIAS;
        }
        boolean isDefaultRow = RouteAliasResolver.AUTO_ALIAS.equals(alias);
        RouteStrategy strategy = RouteStrategy.parseOrNull(row.getDefaultStrategy());
        if (strategy == null) {
            strategy = RouteStrategy.BALANCED;
        }
        ComplexityTier minQualityTier = parseMinQualityTierOrNull(row.getMinQualityTier());
        RouteWeights customWeights = null;
        if (row.getWeightCapability() != null && row.getWeightCost() != null
                && row.getWeightLatency() != null && row.getWeightAvailability() != null
                && row.getWeightCapability() + row.getWeightCost()
                + row.getWeightLatency() + row.getWeightAvailability() == RouteWeights.TOTAL_WEIGHT) {
            customWeights = new RouteWeights(
                    row.getWeightCapability(), row.getWeightCost(),
                    row.getWeightLatency(), row.getWeightAvailability());
        }
        UnpricedModelPolicy unpriced = UnpricedModelPolicy.parseOrNull(row.getUnpricedModelPolicy());
        if (unpriced == null) {
            unpriced = UnpricedModelPolicy.MEDIAN_FALLBACK;
        }
        int ttl = row.getStickinessTtlSeconds() == null
                ? RoutePolicyConfig.DEFAULT_STICKINESS_TTL_SECONDS
                : Math.max(60, Math.min(86400, row.getStickinessTtlSeconds()));
        int attempts = row.getMaxFailoverAttempts() == null
                ? RoutePolicyConfig.DEFAULT_MAX_FAILOVER_ATTEMPTS
                : Math.max(1, Math.min(5, row.getMaxFailoverAttempts()));
        boolean defaultGroupEnabled = !isDefaultRow || !Integer.valueOf(0).equals(row.getDefaultGroupEnabled());
        boolean shadowModeEnabled = isDefaultRow && Integer.valueOf(1).equals(row.getShadowModeEnabled());
        return new RoutePolicyConfig(
                row.getPolicyId(),
                alias,
                isDefaultRow ? null : row.getDisplayName(),
                isDefaultRow ? null : row.getDescription(),
                Integer.valueOf(1).equals(row.getEnabled()),
                defaultGroupEnabled,
                strategy,
                minQualityTier,
                customWeights,
                !Integer.valueOf(0).equals(row.getSessionStickinessEnabled()),
                ttl,
                attempts,
                unpriced,
                shadowModeEnabled,
                row.getVersion() == null ? 0L : row.getVersion(),
                true);
    }

    /** 解析可选最低能力档位保底（仅接受 {@code L2_MODERATE} / {@code L3_COMPLEX}，其余安全回退为空）。 */
    public static ComplexityTier parseMinQualityTierOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (ComplexityTier.L2_MODERATE.name().equals(normalized)) {
            return ComplexityTier.L2_MODERATE;
        }
        if (ComplexityTier.L3_COMPLEX.name().equals(normalized)) {
            return ComplexityTier.L3_COMPLEX;
        }
        return null;
    }

    /** 规范化数据库中持久化的路由别名（去除首尾空白并转小写，空白返回 null）。 */
    public static String normalizeStoredAlias(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    /** 目标路由组门控解析状态。 */
    public enum TargetGroupStatus {
        /** 命中启用中的目标路由组。 */
        ACTIVE,
        /** 租户级智能路由总开关已关闭。 */
        MASTER_DISABLED,
        /** 默认 auto 路由组已独立停用。 */
        DEFAULT_GROUP_DISABLED,
        /** 请求的自定义命名路由组不存在。 */
        CUSTOM_GROUP_NOT_FOUND,
        /** 请求的自定义命名路由组已停用。 */
        CUSTOM_GROUP_DISABLED
    }

    /** 目标路由组解析结果（含拒绝时的标准监控口径与错误契约）。 */
    public record TargetGroupLookup(
            /** 门控解析状态。 */
            TargetGroupStatus status,
            /** 生效路由组策略快照（仅 ACTIVE 时非空）。 */
            RoutePolicyConfig policy,
            /** 自定义组显式成员服务 ID 集合（默认组或拒绝时为空）。 */
            Set<Long> explicitMemberIds,
            /** 拒绝时写入决策指标的 outcome 标签。 */
            String metricOutcome,
            /** 拒绝时写入决策指标的 strategy 标签。 */
            String metricStrategy,
            /** 拒绝时对应的领域错误码。 */
            LlmForwardErrorCodeEnum errorCode,
            /** 拒绝时的自定义错误文案（可空，空时沿用错误码默认文案）。 */
            String errorMessage
    ) {
        /** 判断目标路由组是否允许放行。 */
        public boolean isActive() {
            return status == TargetGroupStatus.ACTIVE;
        }

        /** 转换为生效目标路由组描述符。 */
        public TargetGroupResolution toResolution() {
            return new TargetGroupResolution(policy, explicitMemberIds);
        }

        /** 按错误契约构造标准业务拒绝异常。 */
        public ClientException toRejectionException() {
            return errorMessage == null
                    ? new ClientException(errorCode)
                    : new ClientException(errorMessage, errorCode);
        }

        private static TargetGroupLookup active(RoutePolicyConfig policy, Set<Long> explicitMemberIds) {
            return new TargetGroupLookup(TargetGroupStatus.ACTIVE, policy, explicitMemberIds,
                    null, null, null, null);
        }

        private static TargetGroupLookup rejected(TargetGroupStatus status,
                                                  String metricOutcome,
                                                  String metricStrategy,
                                                  LlmForwardErrorCodeEnum errorCode,
                                                  String errorMessage) {
            return new TargetGroupLookup(status, null, null, metricOutcome, metricStrategy, errorCode, errorMessage);
        }
    }

    /** 生效目标路由组配置与显式成员集合（默认 auto 组时 {@code explicitMemberIds} 为空）。 */
    public record TargetGroupResolution(
            /** 生效路由组策略配置。 */
            RoutePolicyConfig policy,
            /** 自定义命名路由组显式成员服务 ID 集合（默认 auto 组为 null）。 */
            Set<Long> explicitMemberIds
    ) {
    }

    /** 租户全量策略快照（默认 auto 策略行 + 按别名有序映射的自定义命名路由组）。 */
    public record TenantPoliciesSnapshot(
            /** 默认 auto 策略行快照（承载租户总开关 enabled 与默认组开关 defaultGroupEnabled）。 */
            RoutePolicyConfig defaultPolicy,
            /** 租户已创建的自定义命名路由组（key 为规范化别名 {@code auto:<slug>}）。 */
            Map<String, ResolvedCustomGroup> customGroupsByAlias
    ) {
    }

    /** 解析后的单个自定义命名路由组配置及显式成员服务 ID 集合。 */
    public record ResolvedCustomGroup(
            /** 该自定义路由组策略快照。 */
            RoutePolicyConfig policy,
            /** 显式勾选的模型服务 ID 集合。 */
            Set<Long> memberServiceIds
    ) {
    }
}
