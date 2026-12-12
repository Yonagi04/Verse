package com.yonagi.verse.modules.llm.infra.provider;

import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.infra.config.LlmHttpClientConfig;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 原生 Chat Provider 适配器装配配置，保持既有 Bean 名称兼容并统一注入共享池化客户端。
 */
@Configuration(proxyBeanMethods = false)
public class NativeChatAdapterConfiguration {

    @Bean
    public AnthropicChatAdapter anthropicChatAdapter(
            @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient,
            @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_WEB_CLIENT) WebClient webClient) {
        return new AnthropicChatAdapter(restClient, webClient);
    }

    @Bean
    public OllamaChatAdapter ollamaChatAdapter(
            @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient,
            @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_WEB_CLIENT) WebClient webClient) {
        return new OllamaChatAdapter(restClient, webClient);
    }

    @Bean
    public GeminiChatAdapter geminiChatAdapter(
            @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient,
            @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_WEB_CLIENT) WebClient webClient) {
        return new GeminiChatAdapter(restClient, webClient);
    }

    @Bean
    public AzureChatAdapter azureV1ChatAdapter(
            @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient,
            @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_WEB_CLIENT) WebClient webClient) {
        return new AzureChatAdapter(UpstreamProtocol.AZURE_OPENAI_V1, restClient, webClient);
    }

    @Bean
    public AzureChatAdapter azureDeploymentChatAdapter(
            @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient,
            @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_WEB_CLIENT) WebClient webClient) {
        return new AzureChatAdapter(UpstreamProtocol.AZURE_OPENAI_DEPLOYMENT, restClient, webClient);
    }
}
