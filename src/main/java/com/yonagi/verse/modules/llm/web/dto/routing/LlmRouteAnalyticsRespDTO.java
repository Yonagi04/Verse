package com.yonagi.verse.modules.llm.web.dto.routing;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

import java.util.List;

/**
 * 智能模型路由效果分析与参考旗舰省费响应 DTO。
 */
@Data
public class LlmRouteAnalyticsRespDTO {

    /** 当前租户方案是否具备智能模型路由权益。 */
    private Boolean entitled;

    /** 当前登录成员是否具备全租户范围查看权限（管理员）。 */
    private Boolean canReadAll;

    /** 查询时间窗起点（Asia/Shanghai ISO 字符串）。 */
    private String from;

    /** 查询时间窗终点（Asia/Shanghai ISO 字符串，开区间）。 */
    private String to;

    /** 实际统计自然天数。 */
    private Integer windowDays;

    /** 当前方案与平台共同约束的最大可查天数（<= 90）。 */
    private Integer maxSupportedDays;

    /** 窗口内智能路由调用总览指标。 */
    private Summary summary;

    /** 参考旗舰模型预估省费分析（使用固定 BASE 价口径）。 */
    private Savings savings;

    /** 来自审计日志的复杂度与路由决策耗时分布（受套餐审计保留期约束）。 */
    private AuditMetrics auditMetrics;

    /** 当前生效的路由别名下钻筛选值（空表示全部路由流量）。 */
    private String selectedRouteAlias;

    /** 按请求路由别名拆分的调用分布与参考省费列表（窗口内全部路由流量，最多 50 项）。 */
    private List<RouteAliasStatItem> routeAliasDistribution;

    /** 按生效优化策略拆分的分布列表。 */
    private List<StrategyStatItem> strategyDistribution;

    /** 按实际命中模型服务拆分的排行列表（最多 50 项）。 */
    private List<RoutedModelStatItem> routedModels;

    /** 按自然日补齐的路由占比与估算省费趋势（最多 90 项）。 */
    private List<DailyTrendItem> dailyTrend;

    /** 智能路由总览指标。 */
    @Data
    public static class Summary {
        /** 窗口内全部 API_KEY 生产请求数。 */
        private Long totalApiRequests;
        /** 窗口内智能路由请求数。 */
        private Long routedRequests;
        /** 智能路由占比（0~1 小数字符串）。 */
        private String autoRatio;
        /** 智能路由成功请求数。 */
        private Long routedSuccessRequests;
        /** 智能路由非成功请求数。 */
        private Long routedFailedRequests;
        /** 智能路由输入 Token 合计。 */
        private Long routedInputTokens;
        /** 智能路由输出 Token 合计。 */
        private Long routedOutputTokens;
        /** 智能路由总 Token 合计。 */
        private Long routedTotalTokens;
        /** 智能路由已计费请求实付费用合计（CNY 分，精确十进制字符串）。 */
        private String routedActualCostFen;
        /** 智能路由已计费请求数。 */
        private Long pricedRoutedRequests;
        /** 智能路由未定价请求数。 */
        private Long unpricedRoutedRequests;
    }

    /** 参考旗舰模型反事实估算省费。 */
    @Data
    public static class Savings {
        /** 是否具备可计算的省费数据。 */
        private Boolean available;
        /** 不可计算原因码（NO_PRICED_BASELINE / NO_ROUTED_TOKEN_USAGE / null）。 */
        private String unavailableReason;
        /** 参考旗舰基准模型服务业务 ID。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long baselineServiceId;
        /** 参考旗舰基准模型服务别名。 */
        private String baselineModelAlias;
        /** 参考旗舰基准模型厂商标识。 */
        private String baselineProvider;
        /** 参与 Token 反事实对比的路由请求数（TOKEN 计费且 CALCULATED）。 */
        private Long pricedTokenRequests;
        /** 若全部路由 Token 均由参考旗舰处理时的估算基准费用（CNY 分）。 */
        private String baselineEstimatedCostFen;
        /** 参与对比部分的路由实付费用（CNY 分）。 */
        private String actualPricedTokenCostFen;
        /** 估算节省费用（CNY 分，允许为负值表示主动升档至更强模型的增量投入）。 */
        private String estimatedSavingsFen;
        /** 估算节省比例（小数字符串，可为负值）。 */
        private String savingsRate;
        /** 省费估算口径说明文案。 */
        private String methodologyNote;
    }

    /** 审计日志复杂度与决策耗时统计。 */
    @Data
    public static class AuditMetrics {
        /** 当前租户是否同时启用且具备审计权益。 */
        private Boolean auditEnabled;
        /** 当前租户方案审计保留天数。 */
        private Integer auditRetentionDays;
        /** 审计查询起点是否因套餐保留期被自动裁剪。 */
        private Boolean auditWindowClipped;
        /** 统计窗口内命中的路由审计样本数。 */
        private Long auditSampleCount;
        /** 平均路由决策耗时（毫秒，无样本为空）。 */
        private Double avgRouteLatencyMs;
        /** 最大路由决策耗时（毫秒，无样本为空）。 */
        private Integer maxRouteLatencyMs;
        /** 复杂度档位分布列表。 */
        private List<ComplexityStatItem> complexityDistribution;
    }

    /** 复杂度档位统计项。 */
    @Data
    public static class ComplexityStatItem {
        /** 复杂度档位编码（L1_SIMPLE ~ L4_REASONING / UNKNOWN）。 */
        private String complexityTier;
        /** 命中次数。 */
        private Long requestCount;
        /** 在审计样本中的占比（0~1 小数字符串）。 */
        private String ratio;
    }

    /** 请求路由别名（默认组 / 自定义命名路由组）分布与省费项。 */
    @Data
    public static class RouteAliasStatItem {
        /** 请求路由别名（如 {@code auto} / {@code auto:cost} / {@code auto:coding}）。 */
        private String routeAlias;
        /** 路由组展示名（默认内置别名给出中文标签，已删除自定义组回退别名）。 */
        private String displayName;
        /** 路由组当前状态（DEFAULT / ACTIVE / DISABLED / DELETED）。 */
        private String groupStatus;
        /** 命中请求数。 */
        private Long requestCount;
        /** 在窗口全量智能路由请求中的占比（0~1 小数字符串）。 */
        private String ratio;
        /** 消耗总 Token 数。 */
        private Long totalTokens;
        /** 已计费实付费用（CNY 分）。 */
        private String actualCostFen;
        /** 估算参考旗舰省费（CNY 分，无参考基准或无已计费 Token 样本时为空）。 */
        private String estimatedSavingsFen;
        /** 估算参考旗舰省费比例（小数字符串，可为负值，无样本时为空）。 */
        private String savingsRate;
    }

    /** 策略维度统计项。 */
    @Data
    public static class StrategyStatItem {
        /** 生效优化策略编码。 */
        private String strategy;
        /** 命中次数。 */
        private Long requestCount;
        /** 在路由总请求中的占比（0~1 小数字符串）。 */
        private String ratio;
        /** 消耗总 Token 数。 */
        private Long totalTokens;
        /** 已计费实付费用（CNY 分）。 */
        private String actualCostFen;
    }

    /** 实际命中模型排行项。 */
    @Data
    public static class RoutedModelStatItem {
        /** 实际执行模型服务业务 ID。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long serviceId;
        /** 实际执行模型服务别名。 */
        private String modelAlias;
        /** 模型厂商标识（服务仍存在时填充）。 */
        private String provider;
        /** 命中次数。 */
        private Long requestCount;
        /** 在路由总请求中的占比（0~1 小数字符串）。 */
        private String ratio;
        /** 消耗总 Token 数。 */
        private Long totalTokens;
        /** 已计费实付费用（CNY 分）。 */
        private String actualCostFen;
    }

    /** 按日趋势项。 */
    @Data
    public static class DailyTrendItem {
        /** 自然日（yyyy-MM-dd，Asia/Shanghai）。 */
        private String date;
        /** 当日全部 API_KEY 请求数。 */
        private Long totalApiRequests;
        /** 当日智能路由请求数。 */
        private Long routedRequests;
        /** 当日智能路由实付费用（CNY 分）。 */
        private String routedActualCostFen;
        /** 当日参与 Token 对比部分的参考基准费用（CNY 分，无基准为空）。 */
        private String baselineEstimatedCostFen;
        /** 当日估算节省费用（CNY 分，无基准为空）。 */
        private String estimatedSavingsFen;
    }
}
