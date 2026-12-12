package com.yonagi.verse.modules.llm.infra.adapter;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmModelReadPort;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 模型服务与能力只读目录适配器，封装对 {@code LlmServiceMapper} 和 {@code LlmServiceCapabilityMapper} 的跨模块查询。
 */
@Component
@RequiredArgsConstructor
public class LlmModelReadAdapter implements LlmModelReadPort {

    private final LlmServiceMapper serviceMapper;
    private final LlmServiceCapabilityMapper capabilityMapper;
    private final ModelResolver modelResolver;

    @Override
    public Optional<LlmModelView> findService(Long tenantId, Long serviceId) {
        if (tenantId == null || serviceId == null) {
            return Optional.empty();
        }
        LlmServiceDO service = serviceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getDelFlag, 0));
        return Optional.ofNullable(service).map(LlmModelReadAdapter::toView);
    }

    @Override
    public Optional<LlmModelView> findActiveService(Long tenantId, Long serviceId) {
        if (tenantId == null || serviceId == null) {
            return Optional.empty();
        }
        LlmServiceDO service = serviceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getStatus, 1)
                .eq(LlmServiceDO::getDelFlag, 0));
        return Optional.ofNullable(service).map(LlmModelReadAdapter::toView);
    }

    @Override
    public List<LlmModelView> listActiveServices(Long tenantId) {
        return serviceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                        .eq(LlmServiceDO::getTenantId, tenantId)
                        .eq(LlmServiceDO::getStatus, 1)
                        .eq(LlmServiceDO::getDelFlag, 0)
                        .orderByAsc(LlmServiceDO::getServiceId))
                .stream()
                .map(LlmModelReadAdapter::toView)
                .toList();
    }

    @Override
    public List<LlmModelView> listActiveServicesByName(Long tenantId) {
        return serviceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                        .eq(LlmServiceDO::getTenantId, tenantId)
                        .eq(LlmServiceDO::getStatus, 1)
                        .eq(LlmServiceDO::getDelFlag, 0)
                        .orderByAsc(LlmServiceDO::getName))
                .stream()
                .map(LlmModelReadAdapter::toView)
                .toList();
    }

    @Override
    public Map<Long, String> findServiceNames(Long tenantId, Collection<Long> serviceIds) {
        if (serviceIds == null || serviceIds.isEmpty()) {
            return Map.of();
        }
        return serviceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                        .select(LlmServiceDO::getServiceId, LlmServiceDO::getName)
                        .eq(LlmServiceDO::getTenantId, tenantId)
                        .in(LlmServiceDO::getServiceId, serviceIds))
                .stream()
                .collect(Collectors.toMap(LlmServiceDO::getServiceId, LlmServiceDO::getName, (a, b) -> a));
    }

    @Override
    public Map<Long, String> findModelNames(Long tenantId, Collection<Long> serviceIds) {
        if (serviceIds == null || serviceIds.isEmpty()) {
            return Map.of();
        }
        return serviceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                        .select(LlmServiceDO::getServiceId, LlmServiceDO::getModelName)
                        .eq(LlmServiceDO::getTenantId, tenantId)
                        .in(LlmServiceDO::getServiceId, serviceIds))
                .stream()
                .collect(Collectors.toMap(LlmServiceDO::getServiceId, LlmServiceDO::getModelName, (a, b) -> a));
    }

    @Override
    public boolean lockActiveService(Long tenantId, Long serviceId) {
        return tenantId != null && serviceId != null && serviceMapper.lockByServiceId(tenantId, serviceId) != null;
    }

    @Override
    public long countActiveServices(Long tenantId, Collection<Long> serviceIds) {
        if (tenantId == null || serviceIds == null || serviceIds.isEmpty()) {
            return 0L;
        }
        Long count = serviceMapper.selectCount(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0)
                .in(LlmServiceDO::getServiceId, serviceIds));
        return count == null ? 0L : count;
    }

    @Override
    public Optional<UpstreamProtocol> resolveProtocol(Long tenantId, Long serviceId, ModelOperation operation) {
        if (tenantId == null || serviceId == null || operation == null) {
            return Optional.empty();
        }
        LlmServiceDO service = serviceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getStatus, 1)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (service == null) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(modelResolver.protocolFor(service, operation));
        } catch (ClientException ex) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<LlmCapabilityView> findCapability(Long serviceId, String operation) {
        if (serviceId == null || operation == null) {
            return Optional.empty();
        }
        LlmServiceCapabilityDO row = capabilityMapper.selectOne(Wrappers.lambdaQuery(LlmServiceCapabilityDO.class)
                .eq(LlmServiceCapabilityDO::getServiceId, serviceId)
                .eq(LlmServiceCapabilityDO::getOperation, operation));
        if (row == null) {
            return Optional.empty();
        }
        return Optional.of(new LlmCapabilityView(
                row.getServiceId(),
                row.getOperation(),
                Integer.valueOf(1).equals(row.getEnabled()),
                row.getUpstreamProtocol()));
    }

    @Override
    public Set<Long> findDisabledChatServiceIds(Collection<Long> serviceIds) {
        if (serviceIds == null || serviceIds.isEmpty()) {
            return Set.of();
        }
        return capabilityMapper.selectList(Wrappers.lambdaQuery(LlmServiceCapabilityDO.class)
                        .in(LlmServiceCapabilityDO::getServiceId, serviceIds)
                        .eq(LlmServiceCapabilityDO::getOperation, ModelOperation.CHAT_COMPLETIONS.name()))
                .stream()
                .filter(row -> Integer.valueOf(0).equals(row.getEnabled()))
                .map(LlmServiceCapabilityDO::getServiceId)
                .collect(Collectors.toSet());
    }

    public static LlmModelView toView(LlmServiceDO service) {
        return new LlmModelView(
                service.getServiceId(),
                service.getName(),
                service.getModelName(),
                service.getProvider(),
                service.getDescription(),
                service.getContextWindow(),
                service.getProviderSettings(),
                service.getStatus());
    }
}
