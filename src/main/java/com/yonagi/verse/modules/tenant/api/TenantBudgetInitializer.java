package com.yonagi.verse.modules.tenant.api;

/**
 * 新建租户时初始化租户预算台账的端口，由预算域实现。
 */
public interface TenantBudgetInitializer {

    /** 在创建租户事务内初始化租户默认预算台账记录。 */
    void createBudgetLedger(Long tenantId);
}
