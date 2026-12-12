package com.yonagi.verse.modules.llm.api;

import com.yonagi.verse.modules.apikey.api.CostLimitPatch;

/**
 * 模型创建与编辑时的成本预算配置端口，由预算域实现。
 */
public interface ModelBudgetConfigPort {

    /** 校验当前用户在目标租户是否具备管理员权限。 */
    void requireAdmin(Long tenantId, Long userId);

    /** 在新建模型事务内初始化模型预算行并应用初始限额与告警配置。 */
    void create(Long userId, Long tenantId, Long serviceId,
                CostLimitPatch limit, CostWarningPatch warning, PricingConfigReqDTO price);

    /** 锁定指定模型元数据行以保证配置并发修改一致性。 */
    void lockService(Long tenantId, Long serviceId);

    /** 在持锁编辑事务内合并模型成本限额、告警与定价变更。 */
    void mergeForEdit(Long userId, Long tenantId, Long serviceId,
                      CostLimitPatch limit, CostWarningPatch warning, PricingConfigReqDTO price);
}
