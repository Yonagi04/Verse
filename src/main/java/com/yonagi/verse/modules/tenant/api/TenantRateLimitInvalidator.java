package com.yonagi.verse.modules.tenant.api;

/**
 * 租户限流配置变更后清理 RPM 限流器状态的端口，由模型转发域实现。
 */
public interface TenantRateLimitInvalidator {

    /** 清理指定租户的 RPM 限流器配置，使新阈值立即生效。 */
    void invalidateTenantRpm(Long tenantId);
}
