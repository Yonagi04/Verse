package com.yonagi.verse.modules.llm.web.dto.routing;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

import java.util.List;

/**
 * 自定义命名路由组单条详情与候选成员健康状态响应 DTO。
 */
@Data
public class LlmRouteGroupItemRespDTO {

    /** 路由组策略业务 ID（Snowflake）。 */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long policyId;

    /** 完整路由别名（如 auto:coding）。 */
    private String routeAlias;

    /** 自定义别名后缀 slug（如 coding）。 */
    private String slug;

    /** 展示名称（如“研发代码旗舰池”）。 */
    private String displayName;

    /** 路由组说明描述（可空）。 */
    private String description;

    /** 该自定义路由组是否启用（受租户智能路由总开关统一门控）。 */
    private boolean enabled;

    /** 组默认优化策略：BALANCED / COST_FIRST / QUALITY_FIRST / LATENCY_FIRST。 */
    private String defaultStrategy;

    /** 最低能力档位保底：null=不限 / L2_MODERATE / L3_COMPLEX。 */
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

    /** 是否启用多轮会话粘性（按路由组隔离）。 */
    private boolean sessionStickinessEnabled;

    /** 会话粘性 TTL（秒）。 */
    private int stickinessTtlSeconds;

    /** 单次请求最多尝试候选数（1~5）。 */
    private int maxFailoverAttempts;

    /** 未定价模型处理策略：MEDIAN_FALLBACK / PENALIZE。 */
    private String unpricedModelPolicy;

    /** 乐观锁并发版本号。 */
    private long version;

    /** 路由组策略最近更新时间（Asia/Shanghai ISO-8601 字符串，可空）。 */
    private String updatedAt;

    /** 当前处于启用且未删除状态的有效模型数量。 */
    private int activeModelCount;

    /** 已停用或已删除的失效模型数量（运行时将自动跳过）。 */
    private int invalidModelCount;

    /** 组内显式勾选的模型成员列表（含失效状态提示）。 */
    private List<MemberModelItem> members;

    /** 路由组内单个显式成员模型的实时状态视图。 */
    @Data
    public static class MemberModelItem {

        /** LLM 服务业务 ID。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long serviceId;

        /** 模型服务别名（已删除时保留历史名或兜底文案）。 */
        private String name;

        /** 上游供应商标识（可空）。 */
        private String provider;

        /** 上游真实模型名称（可空）。 */
        private String modelName;

        /** 成员实时可用态：ACTIVE / DISABLED / DELETED / UNSUPPORTED（不支持对话路由）。 */
        private String memberStatus;

        /** 该模型是否参与全局默认 auto 池（仅作信息提示，不限制本自定义组使用）。 */
        private boolean participateInAuto;

        /** 该模型合并后的生效能力档位（1~4，服务失效时可空）。 */
        private Integer effectiveTier;

        /** 该模型绑定的能力标签列表。 */
        private List<String> tagCodes;
    }
}
