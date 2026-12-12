package com.yonagi.verse.modules.llm.infra.provider;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.service.ForwardContext;
import com.yonagi.verse.modules.llm.service.UpstreamErrors;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

import java.util.Set;

/**
 * 原生 Chat 协议适配器公共基类，统一承载共享 HTTP 客户端、阻塞转发模板与 OpenAI 响应封装。
 */
public abstract class AbstractNativeChatAdapter implements ProviderAdapter, AdapterRegistration {

    private final RestClient client;
    protected final WebClient webClient;

    protected AbstractNativeChatAdapter(RestClient client, WebClient webClient) {
        this.client = client;
        this.webClient = webClient;
    }

    @Override
    public ModelOperation operation() {
        return ModelOperation.CHAT_COMPLETIONS;
    }

    protected abstract String url(ForwardContext context);

    protected abstract JSONObject request(ForwardContext context, JSONObject input);

    protected abstract JSONObject response(ForwardContext context, JSONObject upstream);

    protected abstract RestClient.RequestBodySpec authenticate(RestClient.RequestBodySpec request,
                                                               ForwardContext context);

    @Override
    public String forward(ForwardContext context) {
        JSONObject input;
        try {
            input = JSON.parseObject(context.getBody());
        } catch (RuntimeException e) {
            throw unsupported();
        }
        if (input == null || input.getJSONArray("messages") == null) {
            throw unsupported();
        }
        JSONObject outbound = request(context, input);
        try {
            String raw = authenticate(
                    client.post().uri(url(context)).contentType(MediaType.APPLICATION_JSON), context)
                    .body(JSON.toJSONString(outbound))
                    .retrieve()
                    .body(String.class);
            JSONObject parsed = JSON.parseObject(raw);
            if (parsed == null) {
                throw UpstreamErrors.from(502, null);
            }
            return JSON.toJSONString(response(context, parsed));
        } catch (RestClientResponseException e) {
            throw UpstreamErrors.from(e.getStatusCode().value(), e.getResponseBodyAsString());
        } catch (ResourceAccessException e) {
            throw UpstreamErrors.transport(e);
        }
    }

    @Override
    public Flux<ServerSentEvent<String>> stream(ForwardContext context) {
        return Flux.error(unsupported());
    }

    protected static void fields(JSONObject input, String... allowed) {
        Set<String> names = Set.of(allowed);
        for (String key : input.keySet()) {
            if (!names.contains(key)) {
                throw unsupported();
            }
        }
    }

    protected static String text(JSONObject message) {
        Object content = message.get("content");
        if (content instanceof String value) {
            return value;
        }
        throw unsupported();
    }

    protected static String base(String url) {
        if (url == null || url.isBlank()) {
            throw unsupported();
        }
        return url.replaceAll("/+$", "");
    }

    protected static JSONObject openAi(ForwardContext context, String content, JSONArray toolCalls,
                                       String finishReason, JSONObject usage) {
        JSONObject message = new JSONObject();
        message.put("role", "assistant");
        message.put("content", content);
        if (toolCalls != null && !toolCalls.isEmpty()) {
            message.put("tool_calls", toolCalls);
        }
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", finishReason);
        JSONObject result = new JSONObject();
        result.put("object", "chat.completion");
        result.put("model", context.getModelName());
        JSONArray choices = new JSONArray();
        choices.add(choice);
        result.put("choices", choices);
        result.put("usage", usage);
        return result;
    }

    protected static JSONObject usage(Long input, Long output) {
        if (input == null || output == null) {
            return null;
        }
        JSONObject usage = new JSONObject();
        usage.put("prompt_tokens", input);
        usage.put("completion_tokens", output);
        usage.put("total_tokens", input + output);
        return usage;
    }

    protected static ServerSentEvent<String> chunk(ForwardContext context, JSONObject delta,
                                                   String finishReason, JSONObject usage) {
        JSONObject envelope = new JSONObject();
        envelope.put("object", "chat.completion.chunk");
        envelope.put("model", context.getModelName());
        if (delta != null || finishReason != null) {
            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            choice.put("delta", delta == null ? new JSONObject() : delta);
            choice.put("finish_reason", finishReason);
            JSONArray choices = new JSONArray();
            choices.add(choice);
            envelope.put("choices", choices);
        } else {
            envelope.put("choices", new JSONArray());
        }
        if (usage != null) {
            envelope.put("usage", usage);
        }
        return ServerSentEvent.builder(JSON.toJSONString(envelope)).build();
    }

    protected static ServerSentEvent<String> done() {
        return ServerSentEvent.builder("[DONE]").build();
    }

    protected static ClientException unsupported() {
        return new ClientException(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
    }
}
