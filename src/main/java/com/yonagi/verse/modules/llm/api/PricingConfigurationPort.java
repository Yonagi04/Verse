package com.yonagi.verse.modules.llm.api;

import java.util.List;
import java.util.Set;

/**
 * 模型当前定价配置与资格校验端口，供预算模块检查模型是否已具备定价就绪条件。
 */
public interface PricingConfigurationPort {

    /** 读取指定模型的当前生效定价配置（未配置时返回 {@code null}）。 */
    PricingConfigRespDTO current(Long serviceId);

    /** 读取主库当前价格资格（不读取详情缓存）。 */
    boolean eligible(Long tenantId, Long serviceId);

    /** 批量读取主库当前价格资格集合。 */
    Set<Long> eligibleBatch(Long tenantId, List<Long> serviceIds);

    /** 校验定价配置参数合法性。 */
    void validate(PricingConfigReqDTO config);
}
