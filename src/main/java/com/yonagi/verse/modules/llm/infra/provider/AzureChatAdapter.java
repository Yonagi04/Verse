package com.yonagi.verse.modules.llm.infra.provider;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.service.ForwardContext;
import com.yonagi.verse.modules.llm.service.UpstreamErrors;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

/**
 * Azure OpenAI v1 与部署路由 Chat 协议适配器。
 */
public final class AzureChatAdapter extends AbstractNativeChatAdapter {

    private final UpstreamProtocol protocol;

    public AzureChatAdapter(UpstreamProtocol protocol, RestClient client, WebClient webClient) {
        super(client, webClient);
        this.protocol = protocol;
    }

    @Override
    public UpstreamProtocol protocol() {
        return protocol;
    }

    @Override
    public String provider() {
        return "azure";
    }

    @Override
    protected RestClient.RequestBodySpec authenticate(RestClient.RequestBodySpec request, ForwardContext context) {
        return request.header("api-key", context.getApiKey());
    }

    @Override
    protected String url(ForwardContext context) {
        String base = base(context.getApiUrl());
        if (protocol == UpstreamProtocol.AZURE_OPENAI_V1) {
            return (base.endsWith("/openai/v1") ? base : base + "/openai/v1") + "/chat/completions";
        }
        JSONObject settings = JSON.parseObject(context.getProviderSettings());
        if (settings == null || settings.getString("deployment") == null
                || settings.getString("apiVersion") == null) {
            throw unsupported();
        }
        return base + "/openai/deployments/" + settings.getString("deployment")
                + "/chat/completions?api-version=" + settings.getString("apiVersion");
    }

    @Override
    protected JSONObject request(ForwardContext context, JSONObject input) {
        JSONObject copy = JSON.parseObject(JSON.toJSONString(input));
        copy.put("model", protocol == UpstreamProtocol.AZURE_OPENAI_DEPLOYMENT
                ? JSON.parseObject(context.getProviderSettings()).getString("deployment")
                : context.getModelName());
        return copy;
    }

    @Override
    protected JSONObject response(ForwardContext context, JSONObject upstream) {
        return upstream;
    }

    @Override
    public Flux<ServerSentEvent<String>> stream(ForwardContext context) {
        JSONObject input = JSON.parseObject(context.getBody());
        if (input == null) {
            return Flux.error(unsupported());
        }
        JSONObject outbound = request(context, input);
        outbound.put("stream", true);
        JSONObject options = outbound.getJSONObject("stream_options");
        if (options == null) {
            options = new JSONObject();
        }
        options.put("include_usage", true);
        outbound.put("stream_options", options);
        return webClient.post()
                .uri(url(context))
                .header("api-key", context.getApiKey())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(JSON.toJSONString(outbound))
                .retrieve()
                .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                .onErrorMap(WebClientResponseException.class,
                        e -> UpstreamErrors.from(e.getStatusCode().value(), e.getResponseBodyAsString()))
                .onErrorMap(WebClientRequestException.class, e -> UpstreamErrors.transport(e));
    }
}
