package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 模型解析实现：显式组合静态路由缓存读取器与实时可用性校验器。
 */
@Component
@RequiredArgsConstructor
public class DefaultModelResolver implements ModelResolver {

    private final ModelRouteCacheReader routeCacheReader;
    private final ModelAvailabilityChecker availabilityChecker;

    @Override
    public void requireBinding(LlmServiceDO service, ModelOperation operation) {
        protocolFor(service, operation);
    }

    @Override
    public UpstreamProtocol protocolFor(LlmServiceDO service, ModelOperation operation) {
        if (service == null || service.getServiceId() == null || operation == null) {
            throw new ClientException(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }
        requireAvailable(service);
        return routeCacheReader.loadProtocol(service.getServiceId(), service.getProvider(), operation);
    }

    @Override
    public LlmServiceDO resolve(Long tenantId, String model) {
        if (tenantId == null || !StringUtils.hasText(model)) {
            throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_FOUND);
        }
        LlmServiceDO service = routeCacheReader.loadRoute(tenantId, model);
        if (service == null) {
            throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_FOUND);
        }
        requireAvailable(service);
        return service;
    }

    /** 资源和提供者状态不能由配置缓存决定；备用模型、Playground 也经绑定校验进入此处。 */
    public void requireAvailable(LlmServiceDO service) {
        availabilityChecker.requireAvailable(service);
    }
}
