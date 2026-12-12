package com.yonagi.verse.modules.apikey.api;

/**
 * API Key 预算行锁与数据完备标记存储端口，由 API Key 模块基础设施层实现。
 */
public interface ApiKeyBudgetStorePort {

    /** 加行锁读取指定租户下的 API Key 预算状态。 */
    ApiKeyBudgetState lockBudgetKey(Long tenantId, Long keyId);

    /** 加行锁读取指定用户拥有的 API Key 预算状态。 */
    ApiKeyBudgetState lockOwnedBudgetKey(Long tenantId, Long keyId, Long userId);

    /** 按物理主键标记 API Key 成本数据不可用原因。 */
    void markCostDataReason(Long id, String reason);

    /** 清除指定 API Key 的成本数据不可用标记。 */
    void clearCostDataReason(Long tenantId, Long keyId);
}
