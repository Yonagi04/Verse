package com.yonagi.verse.modules.llm.infra.config;

import io.netty.channel.ChannelOption;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;

/**
 * LLM 上游转发共享 HTTP 客户端配置。
 *
 * <p>集中管理连接池、超时与资源释放：同步通道基于 Apache HttpClient 5 并显式禁用
 * 自动重试（避免与 {@code UpstreamRetryPolicy} 叠加导致重复计费）和自动重定向（防止向
 * 跨主机目标泄漏上游密钥头）；流式通道基于 Reactor Netty 连接池，chunk 间空闲超时由
 * 上层 Reactor {@code .timeout} 统一控制，不在池化通道上附加持久化 {@code ReadTimeoutHandler}。</p>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LlmUpstreamProperties.class)
public class LlmHttpClientConfig {

    /** 共享同步底层 Apache HttpClient 5 Bean 名称。 */
    public static final String LLM_UPSTREAM_HTTP_CLIENT = "llmUpstreamHttpClient";
    /** 共享同步 RestClient Bean 名称。 */
    public static final String LLM_UPSTREAM_REST_CLIENT = "llmUpstreamRestClient";
    /** 共享流式 Reactor Netty ConnectionProvider Bean 名称。 */
    public static final String LLM_UPSTREAM_CONNECTION_PROVIDER = "llmUpstreamConnectionProvider";
    /** 共享流式 WebClient Bean 名称。 */
    public static final String LLM_UPSTREAM_WEB_CLIENT = "llmUpstreamWebClient";

    @Bean(name = LLM_UPSTREAM_HTTP_CLIENT, destroyMethod = "close")
    public CloseableHttpClient llmUpstreamHttpClient(LlmUpstreamProperties properties) {
        return buildHttpClient(properties);
    }

    @Bean(name = LLM_UPSTREAM_REST_CLIENT)
    public RestClient llmUpstreamRestClient(@Qualifier(LLM_UPSTREAM_HTTP_CLIENT) CloseableHttpClient httpClient) {
        return buildRestClient(httpClient);
    }

    @Bean(name = LLM_UPSTREAM_CONNECTION_PROVIDER, destroyMethod = "dispose")
    public ConnectionProvider llmUpstreamConnectionProvider(LlmUpstreamProperties properties) {
        return buildConnectionProvider(properties);
    }

    @Bean(name = LLM_UPSTREAM_WEB_CLIENT)
    public WebClient llmUpstreamWebClient(
            @Qualifier(LLM_UPSTREAM_CONNECTION_PROVIDER) ConnectionProvider connectionProvider,
            LlmUpstreamProperties properties) {
        return buildWebClient(connectionProvider, properties);
    }

    /** 构建受管池化 Apache HttpClient 5，显式禁重试与禁重定向。 */
    public static CloseableHttpClient buildHttpClient(LlmUpstreamProperties properties) {
        properties.validate();
        ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(properties.getConnectTimeout()))
                .setSocketTimeout(Timeout.ofMilliseconds(properties.getReadTimeout()))
                .build();
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(properties.getConnectionRequestTimeoutMs()))
                .setResponseTimeout(Timeout.ofMilliseconds(properties.getReadTimeout()))
                .build();
        var connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(properties.getMaxConnections())
                .setMaxConnPerRoute(properties.getMaxConnectionsPerRoute())
                .setDefaultConnectionConfig(connectionConfig)
                .build();
        return HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .disableCookieManagement()
                .evictExpiredConnections()
                .evictIdleConnections(TimeValue.ofSeconds(properties.getConnectionIdleTimeoutSeconds()))
                .build();
    }

    /** 基于受管 Apache HttpClient 5 构建共享 RestClient。 */
    public static RestClient buildRestClient(CloseableHttpClient httpClient) {
        return RestClient.builder()
                .requestFactory(new HttpComponentsClientHttpRequestFactory(httpClient))
                .build();
    }

    /** 构建受管 Reactor Netty 连接池。 */
    public static ConnectionProvider buildConnectionProvider(LlmUpstreamProperties properties) {
        properties.validate();
        Duration idleTimeout = Duration.ofSeconds(properties.getConnectionIdleTimeoutSeconds());
        return ConnectionProvider.builder("llm-upstream")
                .maxConnections(properties.getMaxConnections())
                .pendingAcquireTimeout(Duration.ofMillis(properties.getConnectionRequestTimeoutMs()))
                .maxIdleTime(idleTimeout)
                .maxLifeTime(Duration.ofSeconds(properties.getConnectionMaxLifeTimeSeconds()))
                .evictInBackground(idleTimeout)
                .build();
    }

    /** 基于受管 Reactor Netty 连接池构建共享 WebClient（默认不跟随重定向）。 */
    public static WebClient buildWebClient(ConnectionProvider connectionProvider, LlmUpstreamProperties properties) {
        properties.validate();
        HttpClient httpClient = HttpClient.create(connectionProvider)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, properties.getConnectTimeout())
                .responseTimeout(Duration.ofMillis(properties.getStreamIdleTimeoutMs()));
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(properties.getStreamMaxInMemoryBytes()))
                .build();
    }
}
