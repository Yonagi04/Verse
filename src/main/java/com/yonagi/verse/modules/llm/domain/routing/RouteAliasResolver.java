package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 智能路由保留别名与请求头解析器。
 *
 * <p>权威定义系统保留名称 {@code auto}、内置策略别名 {@code auto:{balanced,cost,quality,speed}}
 * 及租户自定义命名路由组 {@code auto:<slug>} 的语法规范，统一供转发入口、控制面与模型命名校验复用。</p>
 */
public final class RouteAliasResolver {

    /** 基础智能路由保留别名。 */
    public static final String AUTO_ALIAS = "auto";

    /** 路由别名保留前缀（大小写不敏感）。 */
    public static final String AUTO_PREFIX = "auto:";

    /** 启用默认 auto 组且有可用候选时通过 {@code GET /api/v1/openai/models} 暴露的内置保留别名列表。 */
    public static final List<String> EXPOSED_ALIASES = List.of(
            "auto", "auto:balanced", "auto:cost", "auto:quality", "auto:speed");

    /** 禁止用作自定义命名路由组 slug 的系统保留词集合。 */
    public static final Set<String> RESERVED_SLUGS = Set.of(
            "balanced", "cost", "quality", "speed", "default", "system");

    /** 自定义路由组 slug 语法规范：小写字母或数字开头，允许小写字母/数字/-/_，长度 2~32。 */
    public static final Pattern CUSTOM_SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{1,31}$");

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
     * 校验是否为内置默认/策略别名（{@code auto} 及 4 个系统策略后缀）。
     */
    public static boolean isBuiltinAlias(String alias) {
        if (alias == null) {
            return false;
        }
        String normalized = alias.trim().toLowerCase(Locale.ROOT);
        return AUTO_ALIAS.equals(normalized) || STRATEGY_ALIASES.containsKey(normalized);
    }

    /**
     * 校验并规范化自定义命名路由组别名，接受裸 slug（如 {@code coding}）或完整别名（如 {@code auto:coding}）。
     *
     * @param rawSlugOrAlias 原始 slug 或完整别名
     * @return 规范化后的完整别名 {@code auto:<slug>}；若不合法或命中保留词返回 {@code null}
     */
    public static String normalizeCustomAliasOrNull(String rawSlugOrAlias) {
        if (rawSlugOrAlias == null || rawSlugOrAlias.isBlank()) {
            return null;
        }
        String normalized = rawSlugOrAlias.trim().toLowerCase(Locale.ROOT);
        String slug = normalized.startsWith(AUTO_PREFIX)
                ? normalized.substring(AUTO_PREFIX.length())
                : normalized;
        if (!CUSTOM_SLUG_PATTERN.matcher(slug).matches() || RESERVED_SLUGS.contains(slug)) {
            return null;
        }
        return AUTO_PREFIX + slug;
    }

    /**
     * 校验任意路由别名（默认 {@code auto}、4 个内置策略别名或语法合法的自定义 {@code auto:<slug>}），
     * 合法返回小写规范化别名，否则返回 {@code null}。
     */
    public static String normalizeAnyValidAliasOrNull(String rawAlias) {
        if (rawAlias == null || rawAlias.isBlank()) {
            return null;
        }
        String normalized = rawAlias.trim().toLowerCase(Locale.ROOT);
        if (AUTO_ALIAS.equals(normalized) || STRATEGY_ALIASES.containsKey(normalized)) {
            return normalized;
        }
        if (normalized.startsWith(AUTO_PREFIX)) {
            return normalizeCustomAliasOrNull(normalized);
        }
        return null;
    }

    /**
     * 解析并校验路由别名与可选控制头，产出规范化解析结果。
     *
     * <p>策略优先级：请求头 {@code X-Verse-Route-Strategy} &gt; 内置别名 {@code auto:{balanced,cost,quality,speed}}
     * &gt; 目标路由组默认策略（此处暂返回 {@code null} 由路由引擎补齐）。</p>
     *
     * @param rawModel 原始请求模型字段
     * @param options  可选路由控制头
     * @return 解析结果；若格式非法抛出 {@link LlmForwardErrorCodeEnum#ROUTE_PARAM_INVALID}
     */
    public static ResolvedRouteRequest resolve(String rawModel, RouteRequestOptions options) {
        if (rawModel == null || rawModel.isBlank()) {
            throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_FOUND);
        }
        String normalizedAlias = rawModel.trim().toLowerCase(Locale.ROOT);
        AliasKind aliasKind;
        String targetPolicyAlias;
        RouteStrategy aliasStrategy = null;

        if (AUTO_ALIAS.equals(normalizedAlias)) {
            aliasKind = AliasKind.DEFAULT_AUTO;
            targetPolicyAlias = AUTO_ALIAS;
        } else if (STRATEGY_ALIASES.containsKey(normalizedAlias)) {
            aliasKind = AliasKind.BUILTIN_STRATEGY;
            targetPolicyAlias = AUTO_ALIAS;
            aliasStrategy = STRATEGY_ALIASES.get(normalizedAlias);
        } else if (normalizedAlias.startsWith(AUTO_PREFIX)) {
            String customAlias = normalizeCustomAliasOrNull(normalizedAlias);
            if (customAlias == null) {
                throw new ClientException(
                        "智能路由别名格式非法：" + rawModel.trim()
                                + "，自定义路由组须满足 auto:<slug>（2~32 位小写字母、数字、-/_，以字母或数字开头且不可使用保留词）",
                        LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID);
            }
            aliasKind = AliasKind.CUSTOM_GROUP;
            targetPolicyAlias = customAlias;
        } else {
            throw new ClientException(
                    "不支持的智能路由别名：" + rawModel.trim()
                            + "，可选值：auto、auto:balanced、auto:cost、auto:quality、auto:speed 或已创建的 auto:<slug>",
                    LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID);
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
        return new ResolvedRouteRequest(
                normalizedAlias, aliasKind, targetPolicyAlias, explicitStrategy, normalizedSessionId);
    }

    /** 路由别名分类。 */
    public enum AliasKind {
        /** 默认全局路由别名 {@code auto}。 */
        DEFAULT_AUTO,
        /** 系统内置策略快捷别名 {@code auto:{balanced,cost,quality,speed}}。 */
        BUILTIN_STRATEGY,
        /** 租户自定义命名路由组别名 {@code auto:<slug>}。 */
        CUSTOM_GROUP
    }

    /**
     * 解析后的智能路由请求入口参数。
     *
     * @param normalizedAlias   归一化后的请求别名（如 {@code auto} / {@code auto:cost} / {@code auto:coding}）
     * @param aliasKind         别名分类
     * @param targetPolicyAlias 对应策略行别名（默认及内置策略均为 {@code auto}，自定义组为 {@code auto:<slug>}）
     * @param explicitStrategy  请求显式指定的策略（可空，空则使用目标路由组默认策略）
     * @param sessionId         校验通过的会话标识（可空）
     */
    public record ResolvedRouteRequest(
            /** 归一化后的请求别名。 */
            String normalizedAlias,
            /** 路由别名分类。 */
            AliasKind aliasKind,
            /** 对应目标策略行别名。 */
            String targetPolicyAlias,
            /** 显式覆盖策略（为空时回退目标组默认策略）。 */
            RouteStrategy explicitStrategy,
            /** 校验通过的会话标识（可空）。 */
            String sessionId
    ) {

        /** 兼容既有 3 参构造器（自动推断分类与目标策略别名）。 */
        public ResolvedRouteRequest(String normalizedAlias, RouteStrategy explicitStrategy, String sessionId) {
            this(normalizedAlias,
                    AUTO_ALIAS.equals(normalizedAlias) ? AliasKind.DEFAULT_AUTO
                            : STRATEGY_ALIASES.containsKey(normalizedAlias)
                            ? AliasKind.BUILTIN_STRATEGY : AliasKind.CUSTOM_GROUP,
                    (AUTO_ALIAS.equals(normalizedAlias) || STRATEGY_ALIASES.containsKey(normalizedAlias))
                            ? AUTO_ALIAS : normalizedAlias,
                    explicitStrategy,
                    sessionId);
        }

        /** 是否为租户自定义命名路由组请求。 */
        public boolean isCustomGroup() {
            return aliasKind == AliasKind.CUSTOM_GROUP;
        }

        /** 返回用于会话粘性 Redis Key 隔离的稳定分组标识段（默认组固定为 {@code default}，自定义组为 slug）。 */
        public String stickyGroupKey() {
            if (targetPolicyAlias == null || AUTO_ALIAS.equals(targetPolicyAlias)) {
                return "default";
            }
            return targetPolicyAlias.startsWith(AUTO_PREFIX)
                    ? targetPolicyAlias.substring(AUTO_PREFIX.length())
                    : targetPolicyAlias;
        }
    }
}
