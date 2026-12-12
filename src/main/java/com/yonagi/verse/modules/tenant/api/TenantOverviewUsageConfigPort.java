package com.yonagi.verse.modules.tenant.api;

/**
 * 租户概览用量报表配置 SPI。
 * 由 usage 模块实现，用于在不反向依赖 usage 内部配置类的前提下读取报表开关和刷新延迟。
 */
public interface TenantOverviewUsageConfigPort {

    /**
     * 用量报表与小时投影是否启用。
     */
    boolean isUsageReportingEnabled();

    /**
     * 近实时投影刷新间隔（毫秒）。
     */
    long usageRefreshDelayMs();
}
