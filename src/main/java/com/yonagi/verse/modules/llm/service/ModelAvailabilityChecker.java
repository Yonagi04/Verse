package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 实时校验模型资源与提供者可调用状态，隔离查询缓存行为与 {@link ModelResolver} 具体实现。
 */
@Component
@RequiredArgsConstructor
public class ModelAvailabilityChecker {

    private final LlmServiceMapper llmServiceMapper;

    /** 资源和提供者状态不能由配置缓存决定；备用模型与 Playground 亦经绑定校验进入此处。 */
    public void requireAvailable(LlmServiceDO service) {
        if (service == null
                || llmServiceMapper.countCallableService(service.getTenantId(), service.getServiceId()) != 1) {
            throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_CONFIGURED);
        }
    }
}
