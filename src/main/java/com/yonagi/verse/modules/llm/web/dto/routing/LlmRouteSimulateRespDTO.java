package com.yonagi.verse.modules.llm.web.dto.routing;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

import java.util.List;

/**
 * 智能模型路由只读模拟（Dry-Run）结果响应 DTO。
 */
@Data
public class LlmRouteSimulateRespDTO {

    /** 模拟协议操作类型：CHAT_COMPLETIONS 或 RESPONSES。 */
    private String operation;

    /** 本次模拟生效策略。 */
    private String effectiveStrategy;

    /** 本次生效能力权重百分比。 */
    private int weightCapability;

    /** 本次生效成本权重百分比。 */
    private int weightCost;

    /** 本次生效延迟权重百分比。 */
    private int weightLatency;

    /** 本次生效可用性权重百分比。 */
    private int weightAvailability;

    /** 判定复杂度档位：L1_SIMPLE / L2_MODERATE / L3_COMPLEX / L4_REASONING。 */
    private String complexityTier;

    /** 判定任务领域：GENERAL / CODE / MATH / ANALYSIS / CREATIVE / EXTRACTION。 */
    private String taskDomain;

    /** 原始复杂度分值（0~100）。 */
    private int rawComplexityScore;

    /** 复杂度判定置信度（0~1）。 */
    private double confidence;

    /** 是否触发了低置信边缘保守升级。 */
    private boolean escalated;

    /** 估算输入 Token 数。 */
    private long estimatedInputTokens;

    /** 请求强制依赖的能力标签编码列表。 */
    private List<String> requiredTags;

    /** 模拟路由决策耗时（毫秒）。 */
    private long routeLatencyMs;

    /** 入围候选模型按综合得分排序明细。 */
    private List<RankedCandidateItem> rankedCandidates;

    /** 被硬约束或运行态过滤淘汰的候选及原因列表。 */
    private List<RejectedCandidateItem> rejectedCandidates;

    /** 入围候选模型评分拆解条目。 */
    @Data
    public static class RankedCandidateItem {

        /** 排序名次（从 1 开始）。 */
        private int rank;

        /** 模型服务业务 ID。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long serviceId;

        /** 模型服务别名。 */
        private String modelAlias;

        /** 上游供应商标识。 */
        private String provider;

        /** 上游真实模型名称。 */
        private String modelName;

        /** 本次操作生效的上游协议。 */
        private String upstreamProtocol;

        /** 生效能力档位（1~4）。 */
        private int effectiveTier;

        /** 能力画像来源：TENANT_OVERRIDE / CATALOG / HEURISTIC。 */
        private String profileSource;

        /** 对应任务领域的有效能力分（0~100）。 */
        private double effectiveCapability;

        /** 估算单次调用费用（CNY 分，未定价时为空）。 */
        private Double estimatedCostFen;

        /** 是否为未配置定价（UNPRICED）模型。 */
        private boolean unpriced;

        /** 归一化能力得分（0~1）。 */
        private double capabilityScore;

        /** 归一化成本得分（0~1）。 */
        private double costScore;

        /** 归一化延迟得分（0~1）。 */
        private double latencyScore;

        /** 归一化可用性得分（0~1）。 */
        private double availabilityScore;

        /** 人工优先级偏置。 */
        private int priorityBoost;

        /** 最终综合得分。 */
        private double totalScore;

        /** 是否触发了质量门槛平滑放宽。 */
        private boolean qualityGateRelaxed;
    }

    /** 被淘汰候选原因条目。 */
    @Data
    public static class RejectedCandidateItem {

        /** 模型服务业务 ID。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long serviceId;

        /** 模型服务别名。 */
        private String modelAlias;

        /** 淘汰原因码。 */
        private String reason;

        /** 是否为运行态临时淘汰（熔断/冷却/限流/预算）。 */
        private boolean runtimeOnly;
    }
}
