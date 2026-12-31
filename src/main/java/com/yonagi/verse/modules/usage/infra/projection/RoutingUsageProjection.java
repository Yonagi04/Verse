package com.yonagi.verse.modules.usage.infra.projection;

import lombok.Data;

import java.math.BigDecimal;

/** 智能路由用量分析 SQL 聚合行投影集合。 */
public final class RoutingUsageProjection {

    private RoutingUsageProjection() {
    }

    /** 总览聚合行。 */
    @Data
    public static class OverviewRow {
        /** 窗口内全部 API_KEY 请求数。 */
        private Long totalApiRequests;
        /** 窗口内智能路由请求数。 */
        private Long routedRequests;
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
        /** 智能路由已计费实付费用合计（分）。 */
        private BigDecimal routedActualCostFen;
        /** 智能路由已计费请求数。 */
        private Long pricedRoutedRequests;
        /** 智能路由未定价请求数。 */
        private Long unpricedRoutedRequests;
        /** 参与 Token 省费对比的路由请求数。 */
        private Long pricedTokenRoutedRequests;
        /** 参与 Token 省费对比的输入 Token 合计。 */
        private Long pricedTokenInputTokens;
        /** 参与 Token 省费对比的缓存命中输入 Token 合计。 */
        private Long pricedTokenCachedInputTokens;
        /** 参与 Token 省费对比的输出 Token 合计。 */
        private Long pricedTokenOutputTokens;
        /** 参与 Token 省费对比的实付费用合计（分）。 */
        private BigDecimal pricedTokenActualCostFen;
    }

    /** 策略维度聚合行。 */
    @Data
    public static class StrategyRow {
        /** 路由策略名称。 */
        private String strategy;
        /** 请求数。 */
        private Long requestCount;
        /** 总 Token 数。 */
        private Long totalTokens;
        /** 实付费用合计（分）。 */
        private BigDecimal actualCostFen;
    }

    /** 实际命中模型维度聚合行。 */
    @Data
    public static class ModelRow {
        /** 实际执行模型服务业务 ID。 */
        private Long serviceId;
        /** 模型别名快照。 */
        private String model;
        /** 请求数。 */
        private Long requestCount;
        /** 总 Token 数。 */
        private Long totalTokens;
        /** 实付费用合计（分）。 */
        private BigDecimal actualCostFen;
    }

    /** 按日趋势聚合行。 */
    @Data
    public static class DailyRow {
        /** 日期字符串（yyyy-MM-dd）。 */
        private String day;
        /** 当日全部 API_KEY 请求数。 */
        private Long totalApiRequests;
        /** 当日智能路由请求数。 */
        private Long routedRequests;
        /** 当日智能路由实付费用（分）。 */
        private BigDecimal routedActualCostFen;
        /** 当日 Token 省费对比输入 Token。 */
        private Long pricedTokenInputTokens;
        /** 当日 Token 省费对比缓存命中输入 Token。 */
        private Long pricedTokenCachedInputTokens;
        /** 当日 Token 省费对比输出 Token。 */
        private Long pricedTokenOutputTokens;
        /** 当日 Token 省费对比实付费用（分）。 */
        private BigDecimal pricedTokenActualCostFen;
    }
}
