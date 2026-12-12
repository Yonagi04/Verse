package com.yonagi.verse.modules.llm.infra.provider;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.service.ForwardContext;
import com.yonagi.verse.modules.llm.service.UpstreamErrors;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ollama 原生 Chat 协议适配器（支持阻塞与 NDJSON 流式转换）。
 */
public final class OllamaChatAdapter extends AbstractNativeChatAdapter {

    private static final MediaType APPLICATION_NDJSON = MediaType.parseMediaType("application/x-ndjson");

    public OllamaChatAdapter(RestClient client, WebClient webClient) {
        super(client, webClient);
    }

    @Override
    public UpstreamProtocol protocol() {
        return UpstreamProtocol.OLLAMA_NATIVE;
    }

    @Override
    public String provider() {
        return "ollama";
    }

    @Override
    protected String url(ForwardContext context) {
        return base(context.getApiUrl()) + "/api/chat";
    }

    @Override
    protected RestClient.RequestBodySpec authenticate(RestClient.RequestBodySpec request, ForwardContext context) {
        return request;
    }

    @Override
    protected JSONObject request(ForwardContext context, JSONObject input) {
        fields(input, "model", "messages", "temperature", "top_p", "max_tokens", "stream", "stop");
        for (Object item : input.getJSONArray("messages")) {
            if (!(item instanceof JSONObject message)) {
                throw unsupported();
            }
            fields(message, "role", "content");
            text(message);
        }
        JSONObject request = new JSONObject();
        request.put("model", context.getModelName());
        request.put("messages", input.getJSONArray("messages"));
        request.put("stream", false);
        JSONObject options = new JSONObject();
        if (input.containsKey("temperature")) {
            options.put("temperature", input.get("temperature"));
        }
        if (input.containsKey("top_p")) {
            options.put("top_p", input.get("top_p"));
        }
        if (input.containsKey("max_tokens")) {
            options.put("num_predict", input.get("max_tokens"));
        }
        if (input.containsKey("stop")) {
            options.put("stop", input.get("stop"));
        }
        if (!options.isEmpty()) {
            request.put("options", options);
        }
        return request;
    }

    @Override
    protected JSONObject response(ForwardContext context, JSONObject upstream) {
        JSONObject message = upstream.getJSONObject("message");
        if (message == null) {
            throw UpstreamErrors.from(502, null);
        }
        return openAi(context, message.getString("content"), null, "stop",
                usage(upstream.getLong("prompt_eval_count"), upstream.getLong("eval_count")));
    }

    @Override
    public Flux<ServerSentEvent<String>> stream(ForwardContext context) {
        JSONObject input = JSON.parseObject(context.getBody());
        if (input == null) {
            return Flux.error(unsupported());
        }
        JSONObject outbound = request(context, input);
        outbound.put("stream", true);
        return Flux.defer(() -> {
            AtomicBoolean finished = new AtomicBoolean();
            AtomicBoolean started = new AtomicBoolean();
            return webClient.post()
                    .uri(url(context))
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(APPLICATION_NDJSON)
                    .bodyValue(JSON.toJSONString(outbound))
                    .retrieve()
                    .bodyToFlux(String.class)
                    .flatMapIterable(raw -> {
                        JSONObject payload = JSON.parseObject(raw);
                        if (payload == null) {
                            return List.<ServerSentEvent<String>>of();
                        }
                        List<ServerSentEvent<String>> events = new ArrayList<>();
                        if (started.compareAndSet(false, true)) {
                            JSONObject role = new JSONObject();
                            role.put("role", "assistant");
                            events.add(chunk(context, role, null, null));
                        }
                        JSONObject message = payload.getJSONObject("message");
                        if (message != null && message.getString("content") != null) {
                            JSONObject delta = new JSONObject();
                            delta.put("content", message.getString("content"));
                            events.add(chunk(context, delta, null, null));
                        }
                        if (Boolean.TRUE.equals(payload.getBoolean("done"))) {
                            finished.set(true);
                            events.add(chunk(context, new JSONObject(), "stop", null));
                            JSONObject usage = usage(payload.getLong("prompt_eval_count"),
                                    payload.getLong("eval_count"));
                            if (usage != null) {
                                events.add(chunk(context, null, null, usage));
                            }
                        }
                        return events;
                    })
                    .onErrorMap(WebClientResponseException.class,
                            e -> UpstreamErrors.from(e.getStatusCode().value(), e.getResponseBodyAsString()))
                    .onErrorMap(WebClientRequestException.class, e -> UpstreamErrors.transport(e))
                    .concatWith(Flux.defer(() -> finished.get() ? Flux.just(done())
                            : Flux.error(UpstreamErrors.from(502, null))));
        });
    }
}
