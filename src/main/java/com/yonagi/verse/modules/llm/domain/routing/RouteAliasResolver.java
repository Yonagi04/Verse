package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 智能路由保留别名与请求头解析器。
 *
 * <p>权威定义系统保留名称 {@code auto} 及 {@code auto:*} 前缀，统一供转发路由入口与模型管理命名校验复用。</p>
 */
public final class RouteAliasResolver {

    /** 基础智能路由保留别名。 */
    public static final String AUTO_ALIAS = "auto";

    /** 策略别名保留前缀（大小写不敏感）。 */
    public static final String AUTO_PREFIX = "auto:";

    /** 启用智能路由且有可用候选时通过 {@code GET /api/v1/openai/models} 暴露的保留别名列表。 */
    public static final List<String> EXPOSED_ALIASES = List.of(
            "auto", "auto:balanced", "auto:cost", "auto:quality", "auto:speed");

    private static final Map<String, RouteStrategy> STRATEGY_ALIASES = Map.of(
            "auto:balanced", RouteStrategy.BALANCED,
            "auto:cost", RouteStrategy.COST_FIRST,
            "auto:quality", RouteStrategy.QUALITY_FIRST,
            "auto:speed", RouteStrategy.LATENCY_FIRST
    );

    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");

    private RouteAliasResolver() {
    }

    /**
     * 判断模型名称是否命中系统保留路由名称（{@code auto} 或任意 {@code auto:*}，大小写不敏感）。
     *
     * @param model 模型名称
     * @return 是否为保留路由别名
     */
    public static boolean isReservedAlias(String model) {
        if (model == null) {
            return false;
        }
        String normalized = model.trim().toLowerCase(Locale.ROOT);
        return AUTO_ALIAS.equals(normalized) || normalized.startsWith(AUTO_PREFIX);
    }

    /**
     * 解析并校验路由别名与可选控制头，产出规范化解析结果。
     *
     * <p>策略优先级：请求头 {@code X-Verse-Route-Strategy} &gt; 别名 {@code auto:*} &gt; 租户默认策略（此处暂返回 {@code null} 由路由引擎补齐）。</p>
     *
     * @param rawModel 原始请求模型字段
     * @param options  可选路由控制头
     * @return 解析结果；若未知 {@code auto:*} 或头格式非法抛出 {@link LlmForwardErrorCodeEnum#ROUTE_PARAM_INVALID}
     */
    public static ResolvedRouteRequest resolve(String rawModel, RouteRequestOptions options) {
        if (rawModel == null || rawModel.isBlank()) {
            throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_FOUND);
        }
        String normalizedAlias = rawModel.trim().toLowerCase(Locale.ROOT);
        RouteStrategy aliasStrategy = null;
        if (!AUTO_ALIAS.equals(normalizedAlias)) {
            aliasStrategy = STRATEGY_ALIASES.get(normalizedAlias);
            if (aliasStrategy == null) {
                throw new ClientException(
                        "不支持的智能路由别名：" + rawModel.trim() + "，可选值：auto、auto:balanced、auto:cost、auto:quality、auto:speed",
                        LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID);
            }
        }
        RouteStrategy headerStrategy = null;
        String normalizedSessionId = null;
        if (options != null) {
            if (options.strategyHeader() != null && !options.strategyHeader().isBlank()) {
                headerStrategy = RouteStrategy.parseOrNull(options.strategyHeader());
                if (headerStrategy == null) {
                    throw new ClientException(
                            "请求头 X-Verse-Route-Strategy 非法，可选值：BALANCED、COST_FIRST、QUALITY_FIRST、LATENCY_FIRST",
                            LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID);
                }
            }
            if (options.sessionId() != null && !options.sessionId().isBlank()) {
                String trimmed = options.sessionId().trim();
                if (!SESSION_ID_PATTERN.matcher(trimmed).matches()) {
                    throw new ClientException(
                            "请求头 X-Verse-Session-Id 格式非法，仅支持 1~128 位字母、数字及 . _ : -",
                            LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID);
                }
                normalizedSessionId = trimmed;
            }
        }
        RouteStrategy explicitStrategy = headerStrategy != null ? headerStrategy : aliasStrategy;
        return new ResolvedRouteRequest(normalizedAlias, explicitStrategy, normalizedSessionId);
    }

    /**
     * 解析后的智能路由请求入口参数。
     *
     * @param normalizedAlias  归一化后的保留别名（如 {@code auto} / {@code auto:cost}）
     * @param explicitStrategy 请求显式指定的策略（可空，空则使用租户默认策略）
     * @param sessionId        校验通过的会话标识（可空）
     */
    public record ResolvedRouteRequest(
            /** 归一化后的保留别名。 */
            String normalizedAlias,
            /** 显式覆盖策略（为空时回退租户默认策略）。 */
            RouteStrategy explicitStrategy,
            /** 校验通过的会话标识（可空）。 */
            String sessionId
    ) {
    }
}
