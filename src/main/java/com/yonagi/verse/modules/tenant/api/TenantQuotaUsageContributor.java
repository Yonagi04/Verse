package com.yonagi.verse.modules.tenant.api;

/**
 * 租户配额使用量汇报 SPI。
 *
 * <p>由下游模块（{@code apikey}、{@code llm}、{@code playground}）在各自 {@code infra/adapter} 中实现，
 * 供 {@code tenant} 模块在不产生循环依赖的前提下聚合实时配额水位与软超限诊断。</p>
 */
public interface TenantQuotaUsageContributor {

    /** 该贡献者负责统计的资源类型。 */
    TenantQuotaResource resource();

    /**
     * 统计当前资源实时使用量。
     *
     * @param tenantId 租户 ID
     * @param userId   当前操作用户 ID（用于成员私有维度配额，如 PlayGround 预设）
     * @return 实时计数
     */
    long countUsage(Long tenantId, Long userId);
}
