package com.yonagi.verse.modules.apikey.api;

/**
 * API Key 成本限额配置与状态查询端口，由预算域实现。
 */
public interface ApiKeyBudgetPort {

    /** 锁定属于指定用户与租户的 API Key 以便校验并修改成本限额。 */
    ApiKeyBudgetState lockOwnedKey(Long tenantId, Long keyId, Long userId);

    /** 在持锁事务内合并成本限额变更补丁。 */
    void merge(ApiKeyBudgetState key, CostLimitPatch patch);

    /** 查询指定 API Key 当前实时成本限额状态。 */
    ApiKeyCostStatusRespDTO status(Long tenantId, Long keyId, Long userId);
}
