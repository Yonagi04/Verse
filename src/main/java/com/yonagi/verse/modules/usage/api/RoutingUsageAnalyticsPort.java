package com.yonagi.verse.modules.usage.api;

import com.yonagi.verse.common.security.UserContext;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 智能路由效果分析专用用量聚合只读端口，由用量域实现并复用 {@code UsageReportAccessPolicy} 权限与过滤边界。
 *
 * <p>本接口归属 {@code modules.usage.api}，严禁引用任何 {@code modules.llm} 类型以保障模块无环依赖。</p>
 */
public interface RoutingUsageAnalyticsPort {

    /**
     * 按租户权限与筛选条件汇总指定时间窗内（硬上限 90 天）的 API Key 生产流量路由用量。
     *
     * @param context         当前登录上下文
     * @param tenantId        租户业务 ID
     * @param from            开始时间（可空，默认最近 7 天）
     * @param to              结束时间（可空，默认次日零点）
     * @param requestedUserId 可选成员筛选（普通成员仅限本人）
     * @param apiKeyId        可选 API Key 筛选
     * @param serviceId       可选模型服务筛选
     * @return 路由用量聚合快照（含规范化后的权限与时间窗边界）
     */
    RoutingUsageSummary summarize(UserContext context,
                                  Long tenantId,
                                  LocalDateTime from,
                                  LocalDateTime to,
                                  Long requestedUserId,
                                  Long apiKeyId,
                                  Long serviceId);

    /**
     * 按租户权限、筛选条件及可选路由别名（{@code routeAlias}）汇总指定时间窗内的 API Key 生产流量路由用量。
     *
     * @param routeAlias 可选路由别名精确筛选（如 {@code auto} / {@code auto:coding}，可空表示全部路由流量）
     */
    default RoutingUsageSummary summarize(UserContext context,
                                          Long tenantId,
                                          LocalDateTime from,
                                          LocalDateTime to,
                                          Long requestedUserId,
                                          Long apiKeyId,
                                          Long serviceId,
                                          String routeAlias) {
        return summarize(context, tenantId, from, to, requestedUserId, apiKeyId, serviceId);
    }

    /** 路由用量完整汇总快照。 */
    record RoutingUsageSummary(
            /** 租户业务 ID。 */ Long tenantId,
            /** 当前用户是否具备全租户只读权限（管理员）。 */ boolean canReadAll,
            /** 生效成员筛选 ID（普通成员强制为本人，管理员未指定时为 null）。 */ Long effectiveUserId,
            /** 生效 API Key 筛选 ID。 */ Long apiKeyId,
            /** 生效服务筛选 ID。 */ Long serviceId,
            /** 规范化时间窗起点（Asia/Shanghai）。 */ LocalDateTime from,
            /** 规范化时间窗终点（Asia/Shanghai，开区间）。 */ LocalDateTime to,
            /** 实际覆盖自然天数。 */ int windowDays,
            /** 当前方案与平台共同约束的最大可查天数（<= 90）。 */ int maxSupportedDays,
            /** 总览汇总指标。 */ Overview overview,
            /** 按生效路由策略拆分的分布（最多 4 项）。 */ List<StrategyRow> strategies,
            /** 按实际命中模型服务拆分的排行（最多 50 项）。 */ List<ModelRow> models,
            /** 按自然日聚合的趋势行（不含空桶，最多 90 项）。 */ List<DailyRow> dailyRows,
            /** 按请求路由别名拆分的分布与 Token 计费明细（窗口全路由流量，最多 50 项）。 */ List<RouteAliasRow> routeAliases) {

        /** 兼容既有 13 参构造器（无路由别名明细时默认空列表）。 */
        public RoutingUsageSummary(Long tenantId,
                                   boolean canReadAll,
                                   Long effectiveUserId,
                                   Long apiKeyId,
                                   Long serviceId,
                                   LocalDateTime from,
                                   LocalDateTime to,
                                   int windowDays,
                                   int maxSupportedDays,
                                   Overview overview,
                                   List<StrategyRow> strategies,
                                   List<ModelRow> models,
                                   List<DailyRow> dailyRows) {
            this(tenantId, canReadAll, effectiveUserId, apiKeyId, serviceId, from, to,
                    windowDays, maxSupportedDays, overview, strategies, models, dailyRows, List.of());
        }
    }

    /** 窗口内 API Key 流量与路由总览指标（已对齐对账调整并排除已注销用户）。 */
    record Overview(
            /** 窗口内全部 API_KEY 请求数。 */ long totalApiRequests,
            /** 窗口内智能路由（或目标路由别名）请求数。 */ long routedRequests,
            /** 智能路由成功请求数。 */ long routedSuccessRequests,
            /** 智能路由非成功请求数。 */ long routedFailedRequests,
            /** 智能路由输入 Token 合计。 */ long routedInputTokens,
            /** 智能路由输出 Token 合计。 */ long routedOutputTokens,
            /** 智能路由总 Token 合计。 */ long routedTotalTokens,
            /** 智能路由全部已计费请求实付费用合计（分）。 */ BigDecimal routedActualCostFen,
            /** 智能路由已计费请求数（cost_status=CALCULATED）。 */ long pricedRoutedRequests,
            /** 智能路由未定价请求数（cost_status=UNPRICED）。 */ long unpricedRoutedRequests,
            /** 参与 Token 反事实省费对比的路由请求数（TOKEN 计费且 CALCULATED）。 */ long pricedTokenRoutedRequests,
            /** 参与 Token 省费对比的输入 Token 合计。 */ long pricedTokenInputTokens,
            /** 参与 Token 省费对比的缓存命中输入 Token 合计。 */ long pricedTokenCachedInputTokens,
            /** 参与 Token 省费对比的输出 Token 合计。 */ long pricedTokenOutputTokens,
            /** 参与 Token 省费对比的实付费用合计（分）。 */ BigDecimal pricedTokenActualCostFen) {
        public static final Overview EMPTY = new Overview(
                0L, 0L, 0L, 0L, 0L, 0L, 0L, BigDecimal.ZERO,
                0L, 0L, 0L, 0L, 0L, 0L, BigDecimal.ZERO);
    }

    /** 按生效策略维度的聚合行。 */
    record StrategyRow(
            /** 路由策略名称（如 BALANCED / COST_FIRST）。 */ String strategy,
            /** 请求数。 */ long requestCount,
            /** 总 Token 数。 */ long totalTokens,
            /** 已计费实付费用（分）。 */ BigDecimal actualCostFen) {
    }

    /** 按实际命中模型服务维度的聚合行。 */
    record ModelRow(
            /** 实际执行模型服务 ID。 */ Long serviceId,
            /** 实际执行模型名快照。 */ String model,
            /** 请求数。 */ long requestCount,
            /** 总 Token 数。 */ long totalTokens,
            /** 已计费实付费用（分）。 */ BigDecimal actualCostFen) {
    }

    /** 按请求路由别名（requested_model）维度的聚合行（含省费反事实对比所需的 Token 明细）。 */
    record RouteAliasRow(
            /** 规范化路由别名（如 {@code auto} / {@code auto:coding}）。 */ String routeAlias,
            /** 请求数。 */ long requestCount,
            /** 总 Token 数。 */ long totalTokens,
            /** 已计费实付费用（分）。 */ BigDecimal actualCostFen,
            /** 参与 Token 省费对比的请求数。 */ long pricedTokenRoutedRequests,
            /** 参与 Token 省费对比的输入 Token 合计。 */ long pricedTokenInputTokens,
            /** 参与 Token 省费对比的缓存命中输入 Token 合计。 */ long pricedTokenCachedInputTokens,
            /** 参与 Token 省费对比的输出 Token 合计。 */ long pricedTokenOutputTokens,
            /** 参与 Token 省费对比的实付费用合计（分）。 */ BigDecimal pricedTokenActualCostFen) {
    }

    /** 按自然日聚合的路由趋势行。 */
    record DailyRow(
            /** 日期字符串（yyyy-MM-dd，Asia/Shanghai）。 */ String day,
            /** 当日全部 API_KEY 请求数。 */ long totalApiRequests,
            /** 当日智能路由请求数。 */ long routedRequests,
            /** 当日智能路由已计费实付费用（分）。 */ BigDecimal routedActualCostFen,
            /** 当日参与 Token 省费对比的输入 Token。 */ long pricedTokenInputTokens,
            /** 当日参与 Token 省费对比的缓存命中输入 Token。 */ long pricedTokenCachedInputTokens,
            /** 当日参与 Token 省费对比的输出 Token。 */ long pricedTokenOutputTokens,
            /** 当日参与 Token 省费对比的实付费用（分）。 */ BigDecimal pricedTokenActualCostFen) {
    }
}
