package com.yonagi.verse.modules.llm.infra.adapter;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.usage.api.UsageModelCatalogPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 模型域对用量报表模型目录端口的实现。
 */
@Component
@RequiredArgsConstructor
public class UsageModelCatalogAdapter implements UsageModelCatalogPort {

    private final LlmServiceMapper llmServiceMapper;

    @Override
    public boolean existsActiveService(Long tenantId, Long serviceId) {
        return llmServiceMapper.exists(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getDelFlag, 0));
    }

    @Override
    public List<ModelOption> listActiveServices(Long tenantId) {
        return llmServiceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                        .eq(LlmServiceDO::getTenantId, tenantId)
                        .eq(LlmServiceDO::getDelFlag, 0)
                        .orderByAsc(LlmServiceDO::getName))
                .stream()
                .map(service -> new ModelOption(service.getServiceId(), service.getName()))
                .toList();
    }
}
