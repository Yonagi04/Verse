package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.llm.api.ModelOperation;

/**
 * 智能路由会话标识统一裁决快照。
 *
 * <p>严格按优先级归一化单次请求的会话来源：
 * {@code previous_response_id}（仅 Responses API） &gt; {@code X-Verse-Session-Id} &gt; {@code prompt_cache_key}。
 * 不同来源携带相同字符串时通过 {@link Source#keySegment()} 在存储键维度物理隔离，严禁串扰。</p>
 */
public record SessionIdentity(
        /** 命中的会话来源枚举。 */
        Source source,
        /** 归一化后的有效会话键值（无效或未提供时为 {@code null}，严禁输出至日志）。 */
        String key,
        /** 是否因原字段存在但格式非法/超长而被跳过或拦截。 */
        boolean invalidSkipped
) {

    /** 无任何会话标识的空实例。 */
    public static final SessionIdentity NONE = new SessionIdentity(Source.NONE, null, false);

    public SessionIdentity {
        if (source == null) {
            source = Source.NONE;
        }
        if (source == Source.NONE || invalidSkipped) {
            key = null;
        }
    }

    /**
     * 基于请求特征与已校验的 {@code X-Verse-Session-Id} 请求头裁决本次请求的会话标识。
     *
     * @param profile                  请求特征快照（可空）
     * @param validatedHeaderSessionId 已经 {@link RouteAliasResolver} 校验通过的请求头会话 ID（可空）
     * @return 不可变会话标识快照
     */
    public static SessionIdentity resolve(RequestProfile profile, String validatedHeaderSessionId) {
        if (profile != null && profile.operation() == ModelOperation.RESPONSES) {
            if (profile.previousResponseId() != null) {
                return new SessionIdentity(Source.PREVIOUS_RESPONSE_ID, profile.previousResponseId(), false);
            }
            if (profile.hasInvalidPreviousResponseId()) {
                return new SessionIdentity(Source.PREVIOUS_RESPONSE_ID, null, true);
            }
        }
        if (validatedHeaderSessionId != null && !validatedHeaderSessionId.isBlank()) {
            return new SessionIdentity(Source.HEADER_SESSION_ID, validatedHeaderSessionId.trim(), false);
        }
        if (profile != null) {
            if (profile.promptCacheKey() != null) {
                return new SessionIdentity(Source.PROMPT_CACHE_KEY, profile.promptCacheKey(), false);
            }
            if (profile.hasInvalidPromptCacheKey()) {
                return new SessionIdentity(Source.PROMPT_CACHE_KEY, null, true);
            }
        }
        return NONE;
    }

    /** 是否持有可直接参与绑定的有效会话键值。 */
    public boolean isPresent() {
        return source != Source.NONE && !invalidSkipped && key != null && !key.isBlank();
    }

    /** 是否命中有效的软粘性来源（{@code X-Verse-Session-Id} 或 {@code prompt_cache_key}）。 */
    public boolean isSoftStickiness() {
        return isPresent() && (source == Source.HEADER_SESSION_ID || source == Source.PROMPT_CACHE_KEY);
    }

    /** 是否进入 Responses {@code previous_response_id} 强绑定路径（含无效 ID 需按强绑定报错）。 */
    public boolean isResponsesBinding() {
        return source == Source.PREVIOUS_RESPONSE_ID;
    }

    /** 是否属于无效的 {@code previous_response_id}（必须快速失败，严禁回退软粘性）。 */
    public boolean isInvalidPreviousResponseId() {
        return source == Source.PREVIOUS_RESPONSE_ID && invalidSkipped;
    }

    /** 是否属于因非法/超长而被静默跳过软粘性的 {@code prompt_cache_key}。 */
    public boolean isInvalidPromptCacheKey() {
        return source == Source.PROMPT_CACHE_KEY && invalidSkipped;
    }

    /** 返回低基数监控指标 {@code source} 标签值。 */
    public String metricSourceTag() {
        return source.metricTag();
    }

    /** 返回用于 Redis 存储键隔离的短来源段（{@code hdr} / {@code pck} / {@code resp}）。 */
    public String keySegment() {
        return source.keySegment();
    }

    /** 显式屏蔽原始会话键值，防止日志与堆栈泄露用户会话标识（INV-06）。 */
    @Override
    public String toString() {
        return "SessionIdentity[source=" + source
                + ", present=" + isPresent()
                + ", invalidSkipped=" + invalidSkipped
                + ']';
    }

    /** 会话标识来源枚举。 */
    public enum Source {
        /** Responses API 响应链强绑定标识（{@code previous_response_id}）。 */
        PREVIOUS_RESPONSE_ID("previous_response_id", "resp"),
        /** 自定义显式请求头会话标识（{@code X-Verse-Session-Id}）。 */
        HEADER_SESSION_ID("header", "hdr"),
        /** OpenAI 原生提示缓存键（{@code prompt_cache_key}）。 */
        PROMPT_CACHE_KEY("prompt_cache_key", "pck"),
        /** 未携带任何会话标识。 */
        NONE("none", "");

        private final String metricTag;
        private final String keySegment;

        Source(String metricTag, String keySegment) {
            this.metricTag = metricTag;
            this.keySegment = keySegment;
        }

        /** 对应 Micrometer 指标 {@code source} 标签取值。 */
        public String metricTag() {
            return metricTag;
        }

        /** 对应 Redis Key 来源隔离段。 */
        public String keySegment() {
            return keySegment;
        }
    }
}
