package com.yonagi.verse.modules.llm.infra.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 租户智能模型路由策略实体（原地乐观锁更新，不采用逻辑删除）。
 */
@Data
@TableName("t_llm_route_policy")
public class LlmRoutePolicyDO {

    /** 自增主键。 */
    private Long id;

    /** 策略唯一业务 ID（Snowflake）。 */
    private Long policyId;

    /** 归属租户业务 ID。 */
    private Long tenantId;

    /** 路由别名：默认 auto 或自定义 auto:&lt;slug&gt;。 */
    private String routeAlias;

    /** route_alias=auto 时为租户智能路由总开关；自定义组时为该组启停开关：0=关闭，1=启用。 */
    private Integer enabled;

    /** 默认 auto 组独立启停开关（仅 route_alias=auto 行生效，0=关闭默认组但不影响自定义组，1=启用）。 */
    private Integer defaultGroupEnabled;

    /** 自定义路由组展示名称（默认 auto 组为空）。 */
    private String displayName;

    /** 自定义路由组描述说明（默认 auto 组为空）。 */
    private String description;

    /** 默认优化策略：BALANCED / COST_FIRST / QUALITY_FIRST / LATENCY_FIRST。 */
    private String defaultStrategy;

    /** 最低能力档位保底：NULL=不限 / L2_MODERATE / L3_COMPLEX。 */
    private String minQualityTier;

    /** 自定义能力权重百分比（0~100，为空按策略默认）。 */
    private Integer weightCapability;

    /** 自定义成本权重百分比（0~100）。 */
    private Integer weightCost;

    /** 自定义延迟权重百分比（0~100）。 */
    private Integer weightLatency;

    /** 自定义可用性权重百分比（0~100）。 */
    private Integer weightAvailability;

    /** 是否启用多轮会话粘性：0=否，1=是。 */
    private Integer sessionStickinessEnabled;

    /** 会话粘性 TTL（秒，60~86400）。 */
    private Integer stickinessTtlSeconds;

    /** 单次请求最多尝试候选数（1~5）。 */
    private Integer maxFailoverAttempts;

    /** 未定价模型处理策略：MEDIAN_FALLBACK / PENALIZE。 */
    private String unpricedModelPolicy;

    /** 是否开启影子模式：0=否，1=是。 */
    private Integer shadowModeEnabled;

    /** 乐观锁并发版本号。 */
    private Long version;

    /** 最近修改人用户 ID。 */
    private Long updatedBy;

    /** 创建时间。 */
    private LocalDateTime createTime;

    /** 更新时间。 */
    private LocalDateTime updateTime;
}
