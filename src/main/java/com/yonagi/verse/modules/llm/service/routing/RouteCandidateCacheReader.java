package com.yonagi.verse.modules.llm.service.routing;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.cache.NoQueryAccess;
import com.yonagi.verse.common.cache.QueryCacheTtl;
import com.yonagi.verse.common.cache.QueryCached;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceRouteProfileDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRoutePolicyMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceRouteProfileMapper;
import com.yonagi.verse.modules.llm.infra.provider.AdapterRegistry;
import com.yonagi.verse.modules.llm.service.LlmMetadataService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 智能路由策略与租户候选模型静态池缓存读取器。
 *
 * <p>完整声明全部 7 张关联表依赖以复用 {@code QueryWriteInterceptor} 自动失效；
 * 能力绑定逻辑与 {@code ModelRouteCacheReader.loadProtocol} 保持严格一致（包含空绑定历史行
 * {@code CHAT_COMPLETIONS + OPENAI_COMPAT} 兜底与 {@link AdapterRegistry#select} 校验）。</p>
 */
@Component
@RequiredArgsConstructor
public class RouteCandidateCacheReader {

    private final LlmRoutePolicyMapper policyMapper;
    private final LlmServiceRouteProfileMapper profileMapper;
    private final LlmServiceMapper serviceMapper;
    private final LlmServiceCapabilityMapper capabilityMapper;
    private final LlmMetadataService metadataService;
    private final AdapterRegistry adapterRegistry;

    /**
     * 加载租户持久化路由策略行（无记录时返回 {@code null} 以利用统一负缓存）。
     */
    @QueryCached(name = "LlmRouting.loadPolicy",
            keyPrefix = RedisKeyConstant.LLM_ROUTING_POLICY_KEY,
            seconds = QueryCacheTtl.HOURS_4,
            access = NoQueryAccess.class,
            tables = {"t_tenant", "t_llm_route_policy"})
    public LlmRoutePolicyDO loadPolicy(Long tenantId) {
        if (tenantId == null) {
            return null;
        }
        return policyMapper.selectOne(Wrappers.lambdaQuery(LlmRoutePolicyDO.class)
                .eq(LlmRoutePolicyDO::getTenantId, tenantId)
                .eq(LlmRoutePolicyDO::getRouteAlias, RouteAliasResolver.AUTO_ALIAS));
    }

    /**
     * 批量加载租户下全部启用模型的静态路由候选池（含能力绑定、标签与租户画像覆写）。
     */
    @QueryCached(name = "LlmRouting.loadCandidatePool",
            keyPrefix = RedisKeyConstant.LLM_ROUTING_CANDIDATE_POOL_KEY,
            seconds = QueryCacheTtl.HOURS_4,
            access = NoQueryAccess.class,
            tables = {"t_tenant", "t_user", "t_llm_service", "t_llm_service_capability",
                    "t_llm_service_tag", "t_llm_service_route_profile", "t_llm_route_policy"})
    public CachedCandidatePool loadCandidatePool(Long tenantId) {
        if (tenantId == null) {
            return new CachedCandidatePool(List.of());
        }
        List<LlmServiceDO> services = serviceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getStatus, 1)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (services == null || services.isEmpty()) {
            return new CachedCandidatePool(List.of());
        }
        List<Long> serviceIds = services.stream().map(LlmServiceDO::getServiceId).toList();
        Map<Long, List<LlmServiceCapabilityDO>> capsByService = capabilityMapper.selectList(
                        Wrappers.lambdaQuery(LlmServiceCapabilityDO.class)
                                .in(LlmServiceCapabilityDO::getServiceId, serviceIds))
                .stream()
                .collect(Collectors.groupingBy(LlmServiceCapabilityDO::getServiceId));
        Map<Long, List<String>> tagsByService = metadataService.tagsByServiceIds(serviceIds);
        Map<Long, LlmServiceRouteProfileDO> profilesByService = new HashMap<>();
        List<LlmServiceRouteProfileDO> profiles = profileMapper.selectList(
                Wrappers.lambdaQuery(LlmServiceRouteProfileDO.class)
                        .eq(LlmServiceRouteProfileDO::getTenantId, tenantId)
                        .in(LlmServiceRouteProfileDO::getServiceId, serviceIds));
        if (profiles != null) {
            for (LlmServiceRouteProfileDO profile : profiles) {
                profilesByService.put(profile.getServiceId(), profile);
            }
        }

        List<CachedCandidateEntry> entries = new ArrayList<>(services.size());
        for (LlmServiceDO service : services) {
            Long sid = service.getServiceId();
            List<OperationBinding> validBindings = resolveValidBindings(
                    service.getProvider(), capsByService.getOrDefault(sid, List.of()));
            List<String> tags = tagsByService.getOrDefault(sid, List.of());
            LlmServiceRouteProfileDO override = profilesByService.get(sid);
            boolean participate = override == null || !Integer.valueOf(0).equals(override.getParticipateInAuto());
            int boost = override == null || override.getPriorityBoost() == null ? 0 : override.getPriorityBoost();
            entries.add(new CachedCandidateEntry(
                    service,
                    validBindings,
                    tags,
                    participate,
                    override == null ? null : override.getCapabilityTier(),
                    override == null ? null : override.getGeneralScore(),
                    override == null ? null : override.getReasoningScore(),
                    override == null ? null : override.getCodingScore(),
                    boost));
        }
        return new CachedCandidatePool(entries);
    }

    private List<OperationBinding> resolveValidBindings(String provider, List<LlmServiceCapabilityDO> rows) {
        List<OperationBinding> result = new ArrayList<>();
        // 与 ModelRouteCacheReader.loadProtocol 保持一致：未配置任何能力绑定的历史行仅保留 Chat + OPENAI_COMPAT。
        if (rows == null || rows.isEmpty()) {
            if (isAdapterAvailable(provider, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT)) {
                result.add(new OperationBinding(
                        ModelOperation.CHAT_COMPLETIONS.name(), UpstreamProtocol.OPENAI_COMPAT.name()));
            }
            return result;
        }
        for (LlmServiceCapabilityDO row : rows) {
            if (!Integer.valueOf(1).equals(row.getEnabled())) {
                continue;
            }
            try {
                ModelOperation op = ModelOperation.valueOf(row.getOperation());
                UpstreamProtocol protocol = UpstreamProtocol.valueOf(row.getUpstreamProtocol());
                if (isAdapterAvailable(provider, op, protocol)) {
                    result.add(new OperationBinding(op.name(), protocol.name()));
                }
            } catch (IllegalArgumentException ignored) {
                // 跳过未知历史枚举值，避免污染同租户其他健康候选
            }
        }
        return result;
    }

    private boolean isAdapterAvailable(String provider, ModelOperation operation, UpstreamProtocol protocol) {
        try {
            adapterRegistry.select(provider, operation, protocol);
            return true;
        } catch (ClientException | IllegalArgumentException unavailable) {
            return false;
        }
    }

    /** 租户静态候选池序列化容器（纯 String 绑定结构，保证 Fastjson2 缓存反序列化零歧义）。 */
    public record CachedCandidatePool(
            /** 租户内所有启用模型静态条目列表。 */
            List<CachedCandidateEntry> entries
    ) {
    }

    /** 单条模型服务缓存条目（含服务实体、有效绑定、标签及画像覆写）。 */
    public record CachedCandidateEntry(
            /** LLM 服务实体（apiKey 为密文）。 */
            LlmServiceDO service,
            /** 已验证存在适配器的操作与协议绑定列表。 */
            List<OperationBinding> bindings,
            /** 能力标签编码列表。 */
            List<String> tags,
            /** 是否参与智能路由候选池。 */
            boolean participateInAuto,
            /** 能力档位覆写（可空）。 */
            Integer overrideTier,
            /** 通用能力分覆写（可空）。 */
            Integer overrideGeneralScore,
            /** 推理能力分覆写（可空）。 */
            Integer overrideReasoningScore,
            /** 代码能力分覆写（可空）。 */
            Integer overrideCodingScore,
            /** 优先级偏置（-20~+20）。 */
            int priorityBoost
    ) {

        /** 转换为领域层纯值对象 {@link RouteCandidateDescriptor}。 */
        public RouteCandidateDescriptor toDescriptor() {
            Map<ModelOperation, UpstreamProtocol> opMap = new EnumMap<>(ModelOperation.class);
            if (bindings != null) {
                for (OperationBinding binding : bindings) {
                    try {
                        opMap.put(ModelOperation.valueOf(binding.operation()),
                                UpstreamProtocol.valueOf(binding.protocol()));
                    } catch (IllegalArgumentException ignored) {
                        // 忽略非法条目
                    }
                }
            }
            Set<String> tagSet = tags == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(tags));
            return new RouteCandidateDescriptor(
                    service.getServiceId(),
                    service.getName(),
                    service.getProvider(),
                    service.getModelName(),
                    service.getProviderSettings(),
                    service.getContextWindow(),
                    service.getMaxOutputTokens(),
                    service.getRateLimitRpm(),
                    service.getRateLimitTpm(),
                    opMap,
                    tagSet,
                    participateInAuto,
                    overrideTier,
                    overrideGeneralScore,
                    overrideReasoningScore,
                    overrideCodingScore,
                    priorityBoost);
        }
    }

    /** 操作与上游协议绑定序列化对。 */
    public record OperationBinding(
            /** 操作枚举名。 */
            String operation,
            /** 上游协议枚举名。 */
            String protocol
    ) {
    }
}
