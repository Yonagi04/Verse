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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 智能模型路由只读能力端口实现，供 PlayGround 工作台实时读取虚拟路由选项与动态聚合参数能力。
 */
@Service
@RequiredArgsConstructor
public class LlmRoutingReadAdapter implements LlmRoutingReadPort {

    private final LlmRoutingProperties properties;
    private final TenantAccessPort tenantAccess;
    private final SmartModelRouter smartModelRouter;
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
        if (alias == null) {
            return null;
        }
        String normalized = alias.trim().toLowerCase(Locale.ROOT);
        return RouteAliasResolver.EXPOSED_ALIASES.contains(normalized) ? normalized : null;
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
            default -> "智能路由";
        };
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
        RoutePolicyConfig policy = smartModelRouter.resolvePolicy(tenantId);
        if (!policy.enabled()) {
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

        int eligibleCount = 0;
        boolean anySystem = false;
        Double tempMin = null;
        Double tempMax = null;
        Double topPMin = null;
        Double topPMax = null;
        Long maxTokens = null;
        Long maxContextWindow = null;

        for (RouteCandidateCacheReader.CachedCandidateEntry entry : pool.entries()) {
            if (entry.service() == null || !entry.participateInAuto()
                    || !callableIds.contains(entry.service().getServiceId())) {
                continue;
            }
            RouteCandidateDescriptor desc = entry.toDescriptor();
            UpstreamProtocol protocol = desc.protocolFor(ModelOperation.CHAT_COMPLETIONS);
            if (protocol == null || !LlmPlanPolicy.isProtocolAllowed(entitlement, protocol)) {
                continue;
            }
            eligibleCount++;
            if (desc.contextWindow() != null && (maxContextWindow == null || desc.contextWindow() > maxContextWindow)) {
                maxContextWindow = desc.contextWindow();
            }
            ModelCapabilities caps = PlaygroundModelParameterPolicy.capabilities(desc.providerSettings(), protocol);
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
        if (eligibleCount == 0) {
            return List.of();
        }

        ModelCapabilities aggregated = new ModelCapabilities(
                anySystem,
                tempMin != null ? new ParameterRange(tempMin, tempMax) : null,
                topPMin != null ? new ParameterRange(topPMin, topPMax) : null,
                maxTokens);

        String defaultStrategyName = policy.defaultStrategy().name();
        List<VirtualRouteModelOption> options = new ArrayList<>(RouteAliasResolver.EXPOSED_ALIASES.size());
        options.add(new VirtualRouteModelOption(
                "auto",
                displayNameForAlias("auto"),
                defaultStrategyName,
                "按租户默认智能路由策略（当前：" + strategyLabel(defaultStrategyName) + "）每轮动态选择最优模型",
                maxContextWindow,
                aggregated));
        options.add(new VirtualRouteModelOption(
                "auto:balanced",
                displayNameForAlias("auto:balanced"),
                "BALANCED",
                "综合能力、价格、延迟与可用性均衡选路",
                maxContextWindow,
                aggregated));
        options.add(new VirtualRouteModelOption(
                "auto:cost",
                displayNameForAlias("auto:cost"),
                "COST_FIRST",
                "满足任务质量门槛的前提下优先选择最低成本模型",
                maxContextWindow,
                aggregated));
        options.add(new VirtualRouteModelOption(
                "auto:quality",
                displayNameForAlias("auto:quality"),
                "QUALITY_FIRST",
                "优先匹配高能力旗舰或深度推理模型",
                maxContextWindow,
                aggregated));
        options.add(new VirtualRouteModelOption(
                "auto:speed",
                displayNameForAlias("auto:speed"),
                "LATENCY_FIRST",
                "优先匹配低首字延迟（TTFT）与高响应速度模型",
                maxContextWindow,
                aggregated));
        return List.copyOf(options);
    }

    private static String strategyLabel(String strategy) {
        return switch (strategy) {
            case "COST_FIRST" -> "成本优先";
            case "QUALITY_FIRST" -> "质量优先";
            case "LATENCY_FIRST" -> "极速优先";
            default -> "均衡";
        };
    }
}
