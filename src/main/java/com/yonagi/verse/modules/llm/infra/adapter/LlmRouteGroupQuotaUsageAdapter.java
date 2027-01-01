package com.yonagi.verse.modules.llm.infra.adapter;

import com.yonagi.verse.modules.llm.infra.mapper.LlmRoutePolicyMapper;
import com.yonagi.verse.modules.tenant.api.TenantQuotaResource;
import com.yonagi.verse.modules.tenant.api.TenantQuotaUsageContributor;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 向租户方案域汇报当前租户已创建的自定义命名路由组总数（避免跨模块循环依赖）。
 */
@Component
@RequiredArgsConstructor
public class LlmRouteGroupQuotaUsageAdapter implements TenantQuotaUsageContributor {

    private final LlmRoutePolicyMapper routePolicyMapper;

    @Override
    public TenantQuotaResource resource() {
        return TenantQuotaResource.ROUTE_GROUP;
    }

    @Override
    public long countUsage(Long tenantId, Long userId) {
        return routePolicyMapper.countCustomGroupsByTenant(tenantId);
    }
}
