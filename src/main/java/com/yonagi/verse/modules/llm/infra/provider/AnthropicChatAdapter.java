package com.yonagi.verse.modules.llm.infra.provider;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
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

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Anthropic Messages 原生 Chat 协议适配器（支持阻塞与 SSE 流式转换）。
 */
public final class AnthropicChatAdapter extends AbstractNativeChatAdapter {

    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final int DEFAULT_MAX_TOKENS = 1024;

    public AnthropicChatAdapter(RestClient client, WebClient webClient) {
        super(client, webClient);
    }

    @Override
    public UpstreamProtocol protocol() {
        return UpstreamProtocol.ANTHROPIC_MESSAGES;
    }

    @Override
    public String provider() {
        return "anthropic";
    }

    @Override
    protected String url(ForwardContext context) {
        return base(context.getApiUrl()) + "/messages";
    }

    @Override
    protected RestClient.RequestBodySpec authenticate(RestClient.RequestBodySpec request, ForwardContext context) {
        return request.header("x-api-key", context.getApiKey())
                .header("anthropic-version", ANTHROPIC_VERSION);
    }

    @Override
    protected JSONObject request(ForwardContext context, JSONObject input) {
        fields(input, "model", "messages", "temperature", "top_p", "max_tokens",
                "stream", "tools", "tool_choice", "stop");
        JSONArray messages = new JSONArray();
        StringBuilder system = new StringBuilder();
        for (Object item : input.getJSONArray("messages")) {
            if (!(item instanceof JSONObject message)) {
                throw unsupported();
            }
            String role = message.getString("role");
            if ("system".equals(role) || "developer".equals(role)) {
                fields(message, "role", "content");
                if (!system.isEmpty()) {
                    system.append("\n");
                }
                system.append(text(message));
            } else if ("user".equals(role) || "assistant".equals(role)) {
                fields(message, "role", "content", "tool_calls");
                JSONObject mapped = new JSONObject();
                mapped.put("role", role);
                JSONArray calls = message.getJSONArray("tool_calls");
                if (calls == null) {
                    mapped.put("content", text(message));
                } else {
                    if (!"assistant".equals(role)) {
                        throw unsupported();
                    }
                    JSONArray blocks = new JSONArray();
                    if (message.get("content") instanceof String content && !content.isEmpty()) {
                        JSONObject block = new JSONObject();
                        block.put("type", "text");
                        block.put("text", content);
                        blocks.add(block);
                    } else if (message.get("content") != null) {
                        throw unsupported();
                    }
                    for (Object callItem : calls) {
                        if (!(callItem instanceof JSONObject call) || !"function".equals(call.getString("type"))) {
                            throw unsupported();
                        }
                        JSONObject function = call.getJSONObject("function");
                        if (function == null) {
                            throw unsupported();
                        }
                        Object args;
                        try {
                            args = JSON.parse(function.getString("arguments"));
                        } catch (RuntimeException e) {
                            throw unsupported();
                        }
                        JSONObject block = new JSONObject();
                        block.put("type", "tool_use");
                        block.put("id", call.getString("id"));
                        block.put("name", function.getString("name"));
                        block.put("input", args);
                        blocks.add(block);
                    }
                    mapped.put("content", blocks);
                }
                messages.add(mapped);
            } else if ("tool".equals(role)) {
                fields(message, "role", "tool_call_id", "content");
                JSONObject block = new JSONObject();
                block.put("type", "tool_result");
                block.put("tool_use_id", message.getString("tool_call_id"));
                block.put("content", text(message));
                JSONArray blocks = new JSONArray();
                blocks.add(block);
                JSONObject mapped = new JSONObject();
                mapped.put("role", "user");
                mapped.put("content", blocks);
                messages.add(mapped);
            } else {
                throw unsupported();
            }
        }
        JSONObject request = new JSONObject();
        request.put("model", context.getModelName());
        request.put("messages", messages);
        request.put("max_tokens",
                input.getInteger("max_tokens") == null ? DEFAULT_MAX_TOKENS : input.getInteger("max_tokens"));
        if (!system.isEmpty()) {
            request.put("system", system.toString());
        }
        for (String key : Set.of("temperature", "top_p")) {
            if (input.containsKey(key)) {
                request.put(key, input.get(key));
            }
        }
        if (input.containsKey("stop")) {
            request.put("stop_sequences", input.get("stop"));
        }
        JSONArray tools = input.getJSONArray("tools");
        if (tools != null) {
            JSONArray mappedTools = new JSONArray();
            for (Object item : tools) {
                if (!(item instanceof JSONObject tool) || !"function".equals(tool.getString("type"))) {
                    throw unsupported();
                }
                JSONObject function = tool.getJSONObject("function");
                if (function == null) {
                    throw unsupported();
                }
                JSONObject mapped = new JSONObject();
                mapped.put("name", function.getString("name"));
                if (function.containsKey("description")) {
                    mapped.put("description", function.get("description"));
                }
                mapped.put("input_schema", function.get("parameters"));
                mappedTools.add(mapped);
            }
            request.put("tools", mappedTools);
        }
        if (input.containsKey("tool_choice")) {
            Object choice = input.get("tool_choice");
            if (choice instanceof String value && Set.of("auto", "none", "required").contains(value)) {
                JSONObject mapped = new JSONObject();
                mapped.put("type", "required".equals(value) ? "any" : value);
                request.put("tool_choice", mapped);
            } else {
                throw unsupported();
            }
        }
        return request;
    }

    @Override
    protected JSONObject response(ForwardContext context, JSONObject upstream) {
        StringBuilder content = new StringBuilder();
        JSONArray calls = new JSONArray();
        JSONArray blocks = upstream.getJSONArray("content");
        if (blocks != null) {
            for (Object item : blocks) {
                if (!(item instanceof JSONObject block)) {
                    continue;
                }
                if ("text".equals(block.getString("type"))) {
                    content.append(block.getString("text"));
                }
                if ("tool_use".equals(block.getString("type"))) {
                    JSONObject function = new JSONObject();
                    function.put("name", block.getString("name"));
                    function.put("arguments", JSON.toJSONString(block.get("input")));
                    JSONObject call = new JSONObject();
                    call.put("id", block.getString("id"));
                    call.put("type", "function");
                    call.put("function", function);
                    calls.add(call);
                }
            }
        }
        JSONObject raw = upstream.getJSONObject("usage");
        String reason = upstream.getString("stop_reason");
        return openAi(context, content.toString(), calls,
                mapStopReason(reason),
                raw == null ? null : usage(raw.getLong("input_tokens"), raw.getLong("output_tokens")));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Flux<ServerSentEvent<String>> stream(ForwardContext context) {
        JSONObject input = JSON.parseObject(context.getBody());
        if (input == null) {
            return Flux.error(unsupported());
        }
        JSONObject outbound = request(context, input);
        outbound.put("stream", true);
        return Flux.defer(() -> {
            AtomicBoolean finished = new AtomicBoolean();
            JSONObject state = new JSONObject();
            state.put("input", null);
            state.put("output", null);
            state.put("toolIndex", 0);
            return webClient.post()
                    .uri(url(context))
                    .header("x-api-key", context.getApiKey())
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.TEXT_EVENT_STREAM)
                    .bodyValue(JSON.toJSONString(outbound))
                    .retrieve()
                    .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                    .handle((event, sink) -> {
                        try {
                            JSONObject payload = JSON.parseObject(event.data());
                            if (payload == null) {
                                return;
                            }
                            String type = event.event() == null ? payload.getString("type") : event.event();
                            if ("message_start".equals(type)) {
                                JSONObject message = payload.getJSONObject("message");
                                JSONObject usage = message == null ? null : message.getJSONObject("usage");
                                if (usage != null) {
                                    state.put("input", usage.getLong("input_tokens"));
                                }
                                JSONObject delta = new JSONObject();
                                delta.put("role", "assistant");
                                sink.next(chunk(context, delta, null, null));
                            } else if ("content_block_start".equals(type)) {
                                JSONObject block = payload.getJSONObject("content_block");
                                if (block != null && "tool_use".equals(block.getString("type"))) {
                                    int index = state.getIntValue("toolIndex");
                                    state.put("toolIndex", index + 1);
                                    JSONObject function = new JSONObject();
                                    function.put("name", block.getString("name"));
                                    function.put("arguments", "");
                                    JSONObject call = new JSONObject();
                                    call.put("index", index);
                                    call.put("id", block.getString("id"));
                                    call.put("type", "function");
                                    call.put("function", function);
                                    JSONArray calls = new JSONArray();
                                    calls.add(call);
                                    JSONObject delta = new JSONObject();
                                    delta.put("tool_calls", calls);
                                    sink.next(chunk(context, delta, null, null));
                                }
                            } else if ("content_block_delta".equals(type)) {
                                JSONObject part = payload.getJSONObject("delta");
                                if (part == null) {
                                    return;
                                }
                                JSONObject delta = new JSONObject();
                                if ("text_delta".equals(part.getString("type"))) {
                                    delta.put("content", part.getString("text"));
                                } else if ("input_json_delta".equals(part.getString("type"))) {
                                    JSONObject function = new JSONObject();
                                    function.put("arguments", part.getString("partial_json"));
                                    JSONObject call = new JSONObject();
                                    call.put("index", Math.max(0, state.getIntValue("toolIndex") - 1));
                                    call.put("function", function);
                                    JSONArray calls = new JSONArray();
                                    calls.add(call);
                                    delta.put("tool_calls", calls);
                                } else {
                                    return;
                                }
                                sink.next(chunk(context, delta, null, null));
                            } else if ("message_delta".equals(type)) {
                                JSONObject usage = payload.getJSONObject("usage");
                                if (usage != null) {
                                    state.put("output", usage.getLong("output_tokens"));
                                }
                                JSONObject delta = payload.getJSONObject("delta");
                                String reason = delta == null ? null : delta.getString("stop_reason");
                                sink.next(chunk(context, new JSONObject(), mapStopReason(reason),
                                        usage(state.getLong("input"), state.getLong("output"))));
                            } else if ("message_stop".equals(type)) {
                                finished.set(true);
                                sink.next(chunk(context, null, null,
                                        usage(state.getLong("input"), state.getLong("output"))));
                            }
                        } catch (RuntimeException e) {
                            sink.error(UpstreamErrors.from(502, null));
                        }
                    })
                    .cast(ServerSentEvent.class)
                    .map(value -> (ServerSentEvent<String>) value)
                    .onErrorMap(WebClientResponseException.class,
                            e -> UpstreamErrors.from(e.getStatusCode().value(), e.getResponseBodyAsString()))
                    .onErrorMap(WebClientRequestException.class, e -> UpstreamErrors.transport(e))
                    .concatWith(Flux.defer(() -> finished.get() ? Flux.just(done())
                            : Flux.error(UpstreamErrors.incompleteStream())));
        });
    }

    private static String mapStopReason(String reason) {
        if ("tool_use".equals(reason)) {
            return "tool_calls";
        }
        if ("max_tokens".equals(reason)) {
            return "length";
        }
        return "stop";
    }
}
