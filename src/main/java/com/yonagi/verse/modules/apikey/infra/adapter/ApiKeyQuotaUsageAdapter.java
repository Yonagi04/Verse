package com.yonagi.verse.modules.apikey.infra.adapter;

import com.yonagi.verse.modules.apikey.infra.mapper.ApiKeyMapper;
import com.yonagi.verse.modules.tenant.api.TenantQuotaResource;
import com.yonagi.verse.modules.tenant.api.TenantQuotaUsageContributor;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Date;

/**
 * 向租户方案域汇报当前租户活跃 API Key 数量（避免循环依赖）。
 */
@Component
@RequiredArgsConstructor
public class ApiKeyQuotaUsageAdapter implements TenantQuotaUsageContributor {

    private final ApiKeyMapper apiKeyMapper;

    @Override
    public TenantQuotaResource resource() {
        return TenantQuotaResource.API_KEY;
    }

    @Override
    public long countUsage(Long tenantId, Long userId) {
        return apiKeyMapper.countActiveKeysByTenant(tenantId, new Date());
    }
}
