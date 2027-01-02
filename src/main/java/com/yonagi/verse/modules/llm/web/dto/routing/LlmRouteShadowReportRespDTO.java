package com.yonagi.verse.modules.llm.web.dto.routing;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

import java.util.List;

/**
 * 智能路由影子模式（Shadow Mode）评估报表响应 DTO。
 */
@Data
public class LlmRouteShadowReportRespDTO {

    /** 当前租户方案是否具备智能路由权益。 */
    private Boolean entitled;

    /** 当前租户智能路由总开关是否处于开启状态。 */
    private Boolean routingEnabled;

    /** 当前影子评估模式是否正在生效（entitled && routingEnabled && policy.defaultGroupEnabled && policy.shadowModeEnabled）。 */
    private Boolean shadowModeEnabled;

    /** 当前平台配置的影子采样率（0~1）。 */
    private Double sampleRate;

    /** 报表统计天数（1~30）。 */
    private Integer windowDays;

    /** Redis 影子统计存储是否发生降级（true 表示暂不可读，不影响主转发链路）。 */
    private Boolean degraded;

    /** 窗口内总采样评估次数。 */
    private Long totalSamples;

    /** 影子推荐与实际模型一致的次数。 */
    private Long matchedSamples;

    /** 影子推荐与实际模型分歧（可切换）的次数。 */
    private Long divergedSamples;

    /** 分歧占比（0~1 小数字符串）。 */
    private String divergenceRate;

    /** 实际模型与影子模型双边均具备定价的有效省费对比样本数。 */
    private Long pricedSamples;

    /** 采样样本中实际模型的同口径估算总费用（CNY 分）。 */
    private String sampledActualCostFen;

    /** 采样样本中影子推荐模型的同口径估算总费用（CNY 分）。 */
    private String sampledShadowCostFen;

    /** 采样样本同口径估算节省费用（CNY 分，允许负值）。 */
    private String sampledSavingsFen;

    /** 预估省费比例（无偏估计，小数字符串）。 */
    private String estimatedSavingsRate;

    /** 平均路由决策耗时（毫秒，无样本为空）。 */
    private Double avgRouteLatencyMs;

    /** 采样请求的复杂度档位分布。 */
    private List<ComplexityItem> complexityDistribution;

    /** Top-10 分歧迁移流向（实际模型 -> 影子推荐模型，不含一致自对）。 */
    private List<TransitionItem> topTransitions;

    /** 按自然日补齐的采样与省费趋势。 */
    private List<DailyItem> dailyTrend;

    /** 复杂度分布项。 */
    @Data
    public static class ComplexityItem {
        /** 复杂度档位编码。 */
        private String complexityTier;
        /** 采样次数。 */
        private Long sampleCount;
        /** 占比（0~1 小数字符串）。 */
        private String ratio;
    }

    /** 分歧模型迁移流向项。 */
    @Data
    public static class TransitionItem {
        /** 是否为超出每日 32 对上限的汇总溢出项。 */
        private Boolean otherBucket;
        /** 原实际调用模型服务业务 ID（溢出项为空）。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long actualServiceId;
        /** 原实际调用模型服务别名。 */
        private String actualModelAlias;
        /** 原实际调用模型厂商标识。 */
        private String actualProvider;
        /** 影子推荐模型服务业务 ID（溢出项为空）。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long shadowServiceId;
        /** 影子推荐模型服务别名。 */
        private String shadowModelAlias;
        /** 影子推荐模型厂商标识。 */
        private String shadowProvider;
        /** 迁移采样次数。 */
        private Long sampleCount;
        /** 在全部采样中的占比（0~1 小数字符串）。 */
        private String ratio;
        /** 该流向双边已定价样本的实际估算费用（CNY 分）。 */
        private String sampledActualCostFen;
        /** 该流向双边已定价样本的影子估算费用（CNY 分）。 */
        private String sampledShadowCostFen;
        /** 该流向估算节省费用（CNY 分）。 */
        private String sampledSavingsFen;
    }

    /** 按自然日影子趋势项。 */
    @Data
    public static class DailyItem {
        /** 日期（yyyy-MM-dd，Asia/Shanghai）。 */
        private String date;
        /** 当日采样次数。 */
        private Long samples;
        /** 当日分歧次数。 */
        private Long divergedSamples;
        /** 当日采样估算节省费用（CNY 分）。 */
        private String sampledSavingsFen;
    }
}
