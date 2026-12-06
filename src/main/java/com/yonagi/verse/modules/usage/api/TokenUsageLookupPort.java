package com.yonagi.verse.modules.usage.api;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * 单次调用用量结算摘要只读查询端口，供演练场工作台展示单次尝试指标，禁止跨模块直连 {@code TokenUsageMapper}。
 */
public interface TokenUsageLookupPort {

    /** 按租户、用户和请求 ID 查询 Playground 调用的用量与费用摘要。 */
    Optional<PlaygroundUsageSummary> findPlaygroundUsage(Long tenantId, Long userId, String requestId);

    /** Playground 单次尝试用量与费用摘要。 */
    record PlaygroundUsageSummary(
            /** 输入 Token 数。 */ Long inputTokens,
            /** 输出 Token 数。 */ Long outputTokens,
            /** 用量来源（EXACT / ESTIMATED / UNKNOWN）。 */ String usageSource,
            /** 费用结算状态。 */ String costStatus,
            /** 预估费用（分）。 */ BigDecimal estimatedCostFen,
            /** 币种。 */ String currency) {
    }
}
