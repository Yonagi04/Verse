package com.yonagi.verse.modules.llm.web.dto.routing;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 创建自定义命名路由组请求 DTO。
 */
@Data
public class LlmRouteGroupCreateReqDTO {

    /** 路由别名后缀 slug（如 coding，或完整 auto:coding；2~32 位小写字母/数字/-/_）。 */
    @NotBlank(message = "路由别名标识不能为空")
    @Size(min = 2, max = 48, message = "路由别名标识长度须在 2~48 字符之间")
    private String slug;

    /** 展示名称（如“研发代码旗舰池”）。 */
    @NotBlank(message = "路由组展示名称不能为空")
    @Size(max = 64, message = "路由组展示名称不能超过 64 字符")
    private String displayName;

    /** 路由组用途说明（可选）。 */
    @Size(max = 255, message = "路由组说明不能超过 255 字符")
    private String description;

    /** 创建后是否立即启用该自定义路由组。 */
    @NotNull(message = "启用状态不能为空")
    private Boolean enabled;

    /** 组内显式候选模型服务 ID 列表（至少选择 1 个当前启用模型）。 */
    @NotEmpty(message = "至少选择 1 个候选模型")
    @Size(max = 200, message = "单个路由组最多绑定 200 个候选模型")
    private List<Long> serviceIds;

    /** 组默认优化策略：BALANCED / COST_FIRST / QUALITY_FIRST / LATENCY_FIRST。 */
    @NotBlank(message = "默认优化策略不能为空")
    private String defaultStrategy;

    /** 可选最低能力档位保底（为空不限，可选 L2_MODERATE / L3_COMPLEX）。 */
    private String minQualityTier;

    /** 自定义能力权重百分比（0~100，须与其余三项同为空或总和等于 100）。 */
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

    /** 是否启用多轮会话粘性（按路由组隔离）。 */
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
}
