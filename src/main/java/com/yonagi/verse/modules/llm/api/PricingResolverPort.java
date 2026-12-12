package com.yonagi.verse.modules.llm.api;

import com.yonagi.verse.modules.usage.api.PricingSnapshot;

import java.time.Instant;

/**
 * 模型实时定价快照解析端口，供预算补账证据评估与演练场价格展示使用。
 */
public interface PricingResolverPort {

    /** 按租户、模型服务和调用时刻解析适用的不可变定价快照。 */
    PricingSnapshot resolve(Long tenantId, Long serviceId, Instant occurredAt);
}
