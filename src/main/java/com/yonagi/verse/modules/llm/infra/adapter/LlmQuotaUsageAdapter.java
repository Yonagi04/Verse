package com.yonagi.verse.modules.llm.infra.adapter;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.tenant.api.TenantQuotaResource;
import com.yonagi.verse.modules.tenant.api.TenantQuotaUsageContributor;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 向租户方案域汇报当前租户接入 LLM 服务总数（避免循环依赖）。
 */
@Component
@RequiredArgsConstructor
public class LlmQuotaUsageAdapter implements TenantQuotaUsageContributor {

    private final LlmServiceMapper llmServiceMapper;

    @Override
    public TenantQuotaResource resource() {
        return TenantQuotaResource.LLM_SERVICE;
    }

    @Override
    public long countUsage(Long tenantId, Long userId) {
        return llmServiceMapper.selectCount(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0));
    }
}
