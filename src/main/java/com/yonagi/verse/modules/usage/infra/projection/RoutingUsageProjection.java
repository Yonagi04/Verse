package com.yonagi.verse.modules.usage.infra.projection;

import lombok.Data;

import java.math.BigDecimal;

/** 智能路由用量分析 SQL 聚合行投影集合。 */
public final class RoutingUsageProjection {

    private RoutingUsageProjection() {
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

    /** 请求路由别名维度聚合行（用于按自定义命名路由组分布与省费下钻）。 */
    @Data
    public static class RouteAliasRow {
        /** 请求路由别名（requested_model）。 */
        private String routeAlias;
        /** 请求数。 */
        private Long requestCount;
        /** 总 Token 数。 */
        private Long totalTokens;
        /** 已计费实付费用合计（分）。 */
        private BigDecimal actualCostFen;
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

    /** 按日趋势聚合行（同时承载可加总览列，由服务层上卷得出 Overview 以避免重复全窗扫描）。 */
    @Data
    public static class DailyRow {
        /** 日期字符串（yyyy-MM-dd）。 */
        private String day;
        /** 当日全部 API_KEY 请求数。 */
        private Long totalApiRequests;
        /** 当日智能路由请求数。 */
        private Long routedRequests;
        /** 当日智能路由成功请求数。 */
        private Long routedSuccessRequests;
        /** 当日智能路由非成功请求数。 */
        private Long routedFailedRequests;
        /** 当日智能路由输入 Token 合计。 */
        private Long routedInputTokens;
        /** 当日智能路由输出 Token 合计。 */
        private Long routedOutputTokens;
        /** 当日智能路由总 Token 合计。 */
        private Long routedTotalTokens;
        /** 当日智能路由实付费用（分）。 */
        private BigDecimal routedActualCostFen;
        /** 当日智能路由已计费请求数。 */
        private Long pricedRoutedRequests;
        /** 当日智能路由未定价请求数。 */
        private Long unpricedRoutedRequests;
        /** 当日参与 Token 省费对比的路由请求数。 */
        private Long pricedTokenRoutedRequests;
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
