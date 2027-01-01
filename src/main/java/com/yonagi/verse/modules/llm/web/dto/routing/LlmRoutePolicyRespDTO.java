package com.yonagi.verse.modules.llm.web.dto.routing;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

import java.util.List;

/**
 * 租户智能模型路由策略与候选模型画像合并响应 DTO。
 */
@Data
public class LlmRoutePolicyRespDTO {

    /** 当前租户套餐是否支持智能模型路由（仅标准版与尊享版为 true）。 */
    private boolean entitled;

    /** 平台级智能模型路由总开关状态。 */
    private boolean globalEnabled;

    /** 持久化策略业务 ID（尚未保存自定义配置时为空）。 */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long policyId;

    /** 路由别名（首期固定为 auto）。 */
    private String routeAlias;

    /** 租户是否启用智能路由（总开关；关闭后默认 auto 与全部自定义组均不可用）。 */
    private boolean enabled;

    /** 默认 auto 组独立启停开关（关闭后仅停用默认 auto 与 4 个系统策略别名，不影响自定义路由组）。 */
    private boolean defaultGroupEnabled;

    /** 默认优化策略：BALANCED / COST_FIRST / QUALITY_FIRST / LATENCY_FIRST。 */
    private String defaultStrategy;

    /** 可选最低能力档位保底（为空表示按复杂度自适应，支持 L2_MODERATE / L3_COMPLEX）。 */
    private String minQualityTier;

    /** 自定义能力权重百分比（0~100，为空表示使用策略默认权重）。 */
    private Integer weightCapability;

    /** 自定义成本权重百分比（0~100）。 */
    private Integer weightCost;

    /** 自定义延迟权重百分比（0~100）。 */
    private Integer weightLatency;

    /** 自定义可用性权重百分比（0~100）。 */
    private Integer weightAvailability;

    /** 当前实际生效的能力权重百分比。 */
    private int effectiveWeightCapability;

    /** 当前实际生效的成本权重百分比。 */
    private int effectiveWeightCost;

    /** 当前实际生效的延迟权重百分比。 */
    private int effectiveWeightLatency;

    /** 当前实际生效的可用性权重百分比。 */
    private int effectiveWeightAvailability;

    /** 是否启用多轮会话粘性。 */
    private boolean sessionStickinessEnabled;

    /** 会话粘性 TTL（秒）。 */
    private int stickinessTtlSeconds;

    /** 单次请求最多尝试候选数（1~5）。 */
    private int maxFailoverAttempts;

    /** 未定价模型处理策略：MEDIAN_FALLBACK / PENALIZE。 */
    private String unpricedModelPolicy;

    /** 是否开启影子模式（仅记录对比日志不影响实际响应）。 */
    private boolean shadowModeEnabled;

    /** 乐观锁并发版本号（未落库时为 0）。 */
    private long version;

    /** 策略最近更新时间（Asia/Shanghai ISO-8601 字符串，未落库修改时为空）。 */
    private String updatedAt;

    /** 租户内全部启用模型的智能路由参与状态与合并能力画像列表。 */
    private List<ModelRouteProfileItem> models;

    /** 单条模型服务的路由画像合并视图。 */
    @Data
    public static class ModelRouteProfileItem {

        /** LLM 服务业务 ID。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long serviceId;

        /** 模型服务别名。 */
        private String name;

        /** 上游供应商标识。 */
        private String provider;

        /** 上游真实模型名称。 */
        private String modelName;

        /** 服务状态：0=停用，1=启用。 */
        private Integer status;

        /** 是否参与智能路由候选池。 */
        private boolean participateInAuto;

        /** 合并后的生效能力档位（1~4）。 */
        private int effectiveTier;

        /** 合并后的生效通用能力分（0~100）。 */
        private int effectiveGeneralScore;

        /** 合并后的生效推理能力分（0~100）。 */
        private int effectiveReasoningScore;

        /** 合并后的生效代码能力分（0~100）。 */
        private int effectiveCodingScore;

        /** 合并后的生效先验速度分（0~100）。 */
        private int effectiveSpeedScore;

        /** 画像来源：TENANT_OVERRIDE / CATALOG / HEURISTIC。 */
        private String profileSource;

        /** 租户显式覆写的能力档位（可空）。 */
        private Integer overrideTier;

        /** 租户显式覆写的通用能力分（可空）。 */
        private Integer overrideGeneralScore;

        /** 租户显式覆写的推理能力分（可空）。 */
        private Integer overrideReasoningScore;

        /** 租户显式覆写的代码能力分（可空）。 */
        private Integer overrideCodingScore;

        /** 租户人工优先级偏置（-20~+20）。 */
        private int priorityBoost;

        /** 模型关联的能力标签编码列表。 */
        private List<String> tagCodes;
    }
}
