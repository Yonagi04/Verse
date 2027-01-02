package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.modules.llm.api.LlmRoutingReadPort;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.PlaygroundModelParameterPolicy;
import com.yonagi.verse.modules.llm.api.PlaygroundModelParameterPolicy.ModelCapabilities;
import com.yonagi.verse.modules.llm.api.PlaygroundModelParameterPolicy.ParameterRange;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.LlmPlanPolicy;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 智能模型路由只读能力端口实现，供 PlayGround 工作台实时读取虚拟路由选项（默认组与自定义命名路由组）与动态聚合参数能力。
 */
@Service
@RequiredArgsConstructor
public class LlmRoutingReadAdapter implements LlmRoutingReadPort {

    private final LlmRoutingProperties properties;
    private final TenantAccessPort tenantAccess;
    private final RoutePolicyResolver policyResolver;
    private final RouteCandidateCacheReader cacheReader;
    private final LlmServiceMapper serviceMapper;

    @Override
    public boolean isReservedRouteAlias(String alias) {
        return RouteAliasResolver.isReservedAlias(alias);
    }

    @Override
    public boolean isSupportedRouteAlias(String alias) {
        return normalizeRouteAlias(alias) != null;
    }

    @Override
    public String normalizeRouteAlias(String alias) {
        return RouteAliasResolver.normalizeAnyValidAliasOrNull(alias);
    }

    @Override
    public String displayNameForAlias(String alias) {
        String normalized = normalizeRouteAlias(alias);
        if (normalized == null) {
            return "智能路由";
        }
        return switch (normalized) {
            case "auto" -> "智能路由 · 默认策略";
            case "auto:balanced" -> "智能路由 · 均衡";
            case "auto:cost" -> "智能路由 · 成本优先";
            case "auto:quality" -> "智能路由 · 质量优先";
            case "auto:speed" -> "智能路由 · 极速优先";
            default -> "智能路由 · " + normalized;
        };
    }

    @Override
    public String displayNameForAlias(Long tenantId, String alias) {
        String normalized = normalizeRouteAlias(alias);
        if (normalized == null) {
            return "智能路由";
        }
        if (RouteAliasResolver.isBuiltinAlias(normalized)) {
            return displayNameForAlias(normalized);
        }
        if (tenantId != null) {
            RoutePolicyResolver.TenantPoliciesSnapshot snapshot = loadPoliciesWithFallback(tenantId);
            RoutePolicyResolver.ResolvedCustomGroup group = snapshot.customGroupsByAlias().get(normalized);
            if (group != null && group.policy() != null
                    && group.policy().displayName() != null && !group.policy().displayName().isBlank()) {
                return "智能路由 · " + group.policy().displayName().trim();
            }
        }
        return "智能路由 · " + normalized;
    }

    @Override
    public List<VirtualRouteModelOption> availablePlaygroundAutoOptions(Long tenantId) {
        if (tenantId == null || !properties.isEnabled()) {
            return List.of();
        }
        TenantSnapshot tenant = tenantAccess.requireActiveTenant(tenantId);
        TenantPlanEntitlement entitlement = tenant.entitlement();
        if (!entitlement.smartRoutingEnabled()) {
            return List.of();
        }
        RoutePolicyResolver.TenantPoliciesSnapshot snapshot = loadPoliciesWithFallback(tenantId);
        RoutePolicyConfig defaultPolicy = snapshot.defaultPolicy();
        // 第二级租户智能路由总开关关闭时，默认 auto 组与所有自定义命名路由组一律不可用。
        if (!defaultPolicy.enabled()) {
            return List.of();
        }
        RouteCandidateCacheReader.CachedCandidatePool pool = cacheReader.loadCandidatePool(tenantId);
        if (pool == null || pool.entries() == null || pool.entries().isEmpty()) {
            return List.of();
        }
        List<Long> callableList = serviceMapper.selectCallableServiceIds(tenantId);
        if (callableList == null || callableList.isEmpty()) {
            return List.of();
        }
        Set<Long> callableIds = new HashSet<>(callableList);

        List<EligibleChatModel> allEligible = new ArrayList<>();
        Map<Long, EligibleChatModel> eligibleById = new HashMap<>();
        for (RouteCandidateCacheReader.CachedCandidateEntry entry : pool.entries()) {
            if (entry.service() == null || !callableIds.contains(entry.service().getServiceId())) {
                continue;
            }
            RouteCandidateDescriptor desc = entry.toDescriptor();
            UpstreamProtocol protocol = desc.protocolFor(ModelOperation.CHAT_COMPLETIONS);
            if (protocol == null || !LlmPlanPolicy.isProtocolAllowed(entitlement, protocol)) {
                continue;
            }
            ModelCapabilities caps = PlaygroundModelParameterPolicy.capabilities(desc.providerSettings(), protocol);
            EligibleChatModel model = new EligibleChatModel(
                    desc.serviceId(), entry.participateInAuto(), desc.contextWindow(), caps);
            allEligible.add(model);
            eligibleById.put(desc.serviceId(), model);
        }
        if (allEligible.isEmpty()) {
            return List.of();
        }

        List<VirtualRouteModelOption> options = new ArrayList<>();
        // 默认 auto 组受 defaultGroupEnabled 开关及模型全局 participateInAuto 约束。
        if (defaultPolicy.defaultGroupEnabled()) {
            List<EligibleChatModel> defaultPool = allEligible.stream()
                    .filter(EligibleChatModel::participateInAuto)
                    .toList();
            AggregatedPool aggregated = aggregateCapabilities(defaultPool);
            if (aggregated != null) {
                String defaultStrategyName = defaultPolicy.defaultStrategy().name();
                options.add(new VirtualRouteModelOption(
                        "auto",
                        displayNameForAlias("auto"),
                        defaultStrategyName,
                        "按租户默认智能路由策略（当前：" + strategyLabel(defaultStrategyName) + "）每轮动态选择最优模型",
                        aggregated.maxContextWindow(),
                        aggregated.capabilities()));
                options.add(new VirtualRouteModelOption(
                        "auto:balanced",
                        displayNameForAlias("auto:balanced"),
                        "BALANCED",
                        "综合能力、价格、延迟与可用性均衡选路",
                        aggregated.maxContextWindow(),
                        aggregated.capabilities()));
                options.add(new VirtualRouteModelOption(
                        "auto:cost",
                        displayNameForAlias("auto:cost"),
                        "COST_FIRST",
                        "满足任务质量门槛的前提下优先选择最低成本模型",
                        aggregated.maxContextWindow(),
                        aggregated.capabilities()));
                options.add(new VirtualRouteModelOption(
                        "auto:quality",
                        displayNameForAlias("auto:quality"),
                        "QUALITY_FIRST",
                        "优先匹配高能力旗舰或深度推理模型",
                        aggregated.maxContextWindow(),
                        aggregated.capabilities()));
                options.add(new VirtualRouteModelOption(
                        "auto:speed",
                        displayNameForAlias("auto:speed"),
                        "LATENCY_FIRST",
                        "优先匹配低首字延迟（TTFT）与高响应速度模型",
                        aggregated.maxContextWindow(),
                        aggregated.capabilities()));
            }
        }

        // 自定义命名路由组使用显式模型池，不受全局 participateInAuto=0 限制。
        for (RoutePolicyResolver.ResolvedCustomGroup group : snapshot.customGroupsByAlias().values()) {
            RoutePolicyConfig cfg = group.policy();
            if (cfg == null || !cfg.enabled() || group.memberServiceIds().isEmpty()) {
                continue;
            }
            List<EligibleChatModel> groupPool = new ArrayList<>();
            for (Long memberId : group.memberServiceIds()) {
                EligibleChatModel eligible = eligibleById.get(memberId);
                if (eligible != null) {
                    groupPool.add(eligible);
                }
            }
            AggregatedPool aggregated = aggregateCapabilities(groupPool);
            if (aggregated == null) {
                continue;
            }
            String strategyName = cfg.defaultStrategy().name();
            String label = cfg.displayName() != null && !cfg.displayName().isBlank()
                    ? "智能路由 · " + cfg.displayName().trim()
                    : "智能路由 · " + cfg.routeAlias();
            String desc = cfg.description() != null && !cfg.description().isBlank()
                    ? cfg.description().trim()
                    : "自定义命名路由组（默认" + strategyLabel(strategyName) + "，共 " + groupPool.size() + " 个可用模型）";
            options.add(new VirtualRouteModelOption(
                    cfg.routeAlias(),
                    label,
                    strategyName,
                    desc,
                    aggregated.maxContextWindow(),
                    aggregated.capabilities()));
        }

        return List.copyOf(options);
    }

    private RoutePolicyResolver.TenantPoliciesSnapshot loadPoliciesWithFallback(Long tenantId) {
        RoutePolicyResolver.TenantPoliciesSnapshot snapshot = policyResolver.loadTenantPolicies(tenantId);
        if (snapshot != null) {
            return snapshot;
        }
        RoutePolicyConfig fallback = policyResolver.resolvePolicy(tenantId);
        return new RoutePolicyResolver.TenantPoliciesSnapshot(
                fallback == null ? RoutePolicyConfig.defaultConfig(false) : fallback,
                Map.of());
    }

    private static AggregatedPool aggregateCapabilities(List<EligibleChatModel> models) {
        if (models == null || models.isEmpty()) {
            return null;
        }
        boolean anySystem = false;
        Double tempMin = null;
        Double tempMax = null;
        Double topPMin = null;
        Double topPMax = null;
        Long maxTokens = null;
        Long maxContextWindow = null;

        for (EligibleChatModel model : models) {
            if (model.contextWindow() != null
                    && (maxContextWindow == null || model.contextWindow() > maxContextWindow)) {
                maxContextWindow = model.contextWindow();
            }
            ModelCapabilities caps = model.capabilities();
            if (caps.system()) {
                anySystem = true;
            }
            if (caps.temperature() != null) {
                tempMin = tempMin == null ? caps.temperature().min() : Math.min(tempMin, caps.temperature().min());
                tempMax = tempMax == null ? caps.temperature().max() : Math.max(tempMax, caps.temperature().max());
            }
            if (caps.topP() != null) {
                topPMin = topPMin == null ? caps.topP().min() : Math.min(topPMin, caps.topP().min());
                topPMax = topPMax == null ? caps.topP().max() : Math.max(topPMax, caps.topP().max());
            }
            if (caps.maxTokens() != null && (maxTokens == null || caps.maxTokens() > maxTokens)) {
                maxTokens = caps.maxTokens();
            }
        }
        ModelCapabilities aggregated = new ModelCapabilities(
                anySystem,
                tempMin != null ? new ParameterRange(tempMin, tempMax) : null,
                topPMin != null ? new ParameterRange(topPMin, topPMax) : null,
                maxTokens);
        return new AggregatedPool(maxContextWindow, aggregated);
    }

    private static String strategyLabel(String strategy) {
        return switch (strategy) {
            case "COST_FIRST" -> "成本优先";
            case "QUALITY_FIRST" -> "质量优先";
            case "LATENCY_FIRST" -> "极速优先";
            default -> "均衡";
        };
    }

    private record EligibleChatModel(
            Long serviceId,
            boolean participateInAuto,
            Long contextWindow,
            ModelCapabilities capabilities) {
    }

    private record AggregatedPool(
            Long maxContextWindow,
            ModelCapabilities capabilities) {
    }
}
