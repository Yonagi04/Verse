package com.yonagi.verse.modules.usage.infra.adapter;

import com.yonagi.verse.modules.tenant.api.TenantOverviewUsageConfigPort;
import com.yonagi.verse.modules.usage.infra.config.UsageReportingProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 将 usage 模块的报表配置适配为租户概览所需的只读配置 SPI。
 */
@Component
@RequiredArgsConstructor
public class TenantOverviewUsageConfigAdapter implements TenantOverviewUsageConfigPort {

    private final UsageReportingProperties properties;

    @Override
    public boolean isUsageReportingEnabled() {
        return properties.isEnabled();
    }

    @Override
    public long usageRefreshDelayMs() {
        return properties.getRefreshDelayMs();
    }
}
