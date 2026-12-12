package com.yonagi.verse.modules.llm.infra.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * LLM 上游转发 HTTP 客户端、并发执行与流式超时统一配置。
 */
@Data
@ConfigurationProperties(prefix = "verse.llm.upstream")
public class LlmUpstreamProperties {

    /** 上游 TCP 建连超时（毫秒）。 */
    private int connectTimeout = 5000;

    /** 上游同步请求响应与读取超时（毫秒）。 */
    private int readTimeout = 120000;

    /** 同模型安全重试次数（不含首次调用）。 */
    private int maxRetries = 1;

    /** 同步调用单次等待上限（毫秒）。 */
    private long timeLimitMs = 120000L;

    /** 单实例同步上游执行并发上限。 */
    private int maxConcurrency = 32;

    /** 关闭执行池前的有界等待时长（毫秒）。 */
    private long shutdownGraceMs = 5000L;

    /** 流式上游首包响应与 chunk 间空闲超时（毫秒）。 */
    private long streamIdleTimeoutMs = 120000L;

    /** 共享 HTTP 连接池总连接上限。 */
    private int maxConnections = 128;

    /** 共享 HTTP 连接池单路由连接上限。 */
    private int maxConnectionsPerRoute = 32;

    /** 从连接池借用连接的最大等待时长（毫秒）。 */
    private int connectionRequestTimeoutMs = 5000;

    /** 空闲连接驱逐阈值（秒）。 */
    private int connectionIdleTimeoutSeconds = 30;

    /** 连接最大存活时长（秒）。 */
    private int connectionMaxLifeTimeSeconds = 300;

    /** 流式单帧最大内存缓冲上限（字节）。 */
    private int streamMaxInMemoryBytes = 2 * 1024 * 1024;

    /**
     * 校验关键超时与连接池配置边界，防止无效参数静默降级为无界等待。
     */
    public void validate() {
        if (connectTimeout <= 0 || readTimeout <= 0 || timeLimitMs <= 0 || streamIdleTimeoutMs <= 0) {
            throw new IllegalArgumentException("LLM 上游超时参数必须大于 0");
        }
        if (maxRetries < 0 || shutdownGraceMs < 0) {
            throw new IllegalArgumentException("LLM 上游重试次数和关闭等待时长不能为负数");
        }
        if (maxConcurrency <= 0 || maxConnections <= 0 || maxConnectionsPerRoute <= 0
                || connectionRequestTimeoutMs <= 0 || connectionIdleTimeoutSeconds <= 0
                || connectionMaxLifeTimeSeconds <= 0 || streamMaxInMemoryBytes <= 0) {
            throw new IllegalArgumentException("LLM 上游连接池和容量参数必须大于 0");
        }
        if (maxConnectionsPerRoute > maxConnections) {
            throw new IllegalArgumentException("单路由连接数上限不能超过总连接数上限");
        }
    }
}
