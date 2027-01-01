package com.yonagi.verse.modules.llm.web.dto.routing;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 更新租户智能模型路由策略请求 DTO。
 */
@Data
public class LlmRoutePolicyUpdateReqDTO {

    /** 是否启用智能路由（租户总开关）。 */
    @NotNull(message = "是否启用智能路由不能为空")
    private Boolean enabled;

    /** 默认 auto 组独立启停开关（可空；为空时保持原值或新建默认 true）。 */
    private Boolean defaultGroupEnabled;

    /** 默认优化策略：BALANCED / COST_FIRST / QUALITY_FIRST / LATENCY_FIRST。 */
    @NotBlank(message = "默认优化策略不能为空")
    private String defaultStrategy;

    /** 可选最低能力档位保底（可空；仅支持 L2_MODERATE / L3_COMPLEX）。 */
    private String minQualityTier;

    /** 自定义能力权重百分比（0~100，须与其余三项同为空或总和为 100）。 */
    @Min(value = 0, message = "能力权重不能小于 0")
    @Max(value = 100, message = "能力权重不能大于 100")
    private Integer weightCapability;

    /** 自定义成本权重百分比（0~100）。 */
    @Min(value = 0, message = "成本权重不能小于 0")
    @Max(value = 100, message = "成本权重不能大于 100")
    private Integer weightCost;

    /** 自定义延迟权重百分比（0~100）。 */
    @Min(value = 0, message = "延迟权重不能小于 0")
    @Max(value = 100, message = "延迟权重不能大于 100")
    private Integer weightLatency;

    /** 自定义可用性权重百分比（0~100）。 */
    @Min(value = 0, message = "可用性权重不能小于 0")
    @Max(value = 100, message = "可用性权重不能大于 100")
    private Integer weightAvailability;

    /** 是否启用多轮会话粘性。 */
    @NotNull(message = "是否启用会话粘性不能为空")
    private Boolean sessionStickinessEnabled;

    /** 会话粘性 TTL（秒，范围 60~86400）。 */
    @NotNull(message = "会话粘性 TTL 不能为空")
    @Min(value = 60, message = "会话粘性 TTL 不能小于 60 秒")
    @Max(value = 86400, message = "会话粘性 TTL 不能超过 86400 秒")
    private Integer stickinessTtlSeconds;

    /** 单次请求最多尝试候选数（范围 1~5）。 */
    @NotNull(message = "最大候选尝试次数不能为空")
    @Min(value = 1, message = "最大候选尝试次数不能小于 1")
    @Max(value = 5, message = "最大候选尝试次数不能大于 5")
    private Integer maxFailoverAttempts;

    /** 未定价模型处理策略：MEDIAN_FALLBACK / PENALIZE。 */
    @NotBlank(message = "未定价模型处理策略不能为空")
    private String unpricedModelPolicy;

    /** 是否启用影子模式。 */
    @NotNull(message = "是否启用影子模式不能为空")
    private Boolean shadowModeEnabled;

    /** 期望乐观锁并发版本号（首次保存传 0）。 */
    @NotNull(message = "期望版本号不能为空")
    @Min(value = 0, message = "期望版本号不能为负数")
    private Long expectedVersion;
}
