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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Gemini GenerateContent 原生 Chat 协议适配器（支持阻塞与 SSE 流式转换）。
 */
public final class GeminiChatAdapter extends AbstractNativeChatAdapter {

    public GeminiChatAdapter(RestClient client, WebClient webClient) {
        super(client, webClient);
    }

    @Override
    public UpstreamProtocol protocol() {
        return UpstreamProtocol.GEMINI_GENERATE_CONTENT;
    }

    @Override
    public String provider() {
        return "gemini";
    }

    @Override
    protected String url(ForwardContext context) {
        return base(context.getApiUrl()) + "/models/"
                + URLEncoder.encode(context.getModelName(), StandardCharsets.UTF_8)
                + ":generateContent";
    }

    @Override
    protected RestClient.RequestBodySpec authenticate(RestClient.RequestBodySpec request, ForwardContext context) {
        return request.header("x-goog-api-key", context.getApiKey());
    }

    @Override
    protected JSONObject request(ForwardContext context, JSONObject input) {
        fields(input, "model", "messages", "temperature", "top_p", "max_tokens", "stream", "tools", "stop");
        JSONArray contents = new JSONArray();
        StringBuilder system = new StringBuilder();
        Map<String, String> toolNames = new HashMap<>();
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
                JSONObject content = new JSONObject();
                content.put("role", "assistant".equals(role) ? "model" : "user");
                JSONArray parts = new JSONArray();
                if (message.get("content") instanceof String value && !value.isEmpty()) {
                    JSONObject part = new JSONObject();
                    part.put("text", value);
                    parts.add(part);
                } else if (message.get("content") != null) {
                    throw unsupported();
                }
                JSONArray calls = message.getJSONArray("tool_calls");
                if (calls != null) {
                    if (!"assistant".equals(role)) {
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
                        JSONObject functionCall = new JSONObject();
                        functionCall.put("name", function.getString("name"));
                        functionCall.put("args", args);
                        JSONObject part = new JSONObject();
                        part.put("functionCall", functionCall);
                        parts.add(part);
                        toolNames.put(call.getString("id"), function.getString("name"));
                    }
                }
                if (parts.isEmpty()) {
                    throw unsupported();
                }
                content.put("parts", parts);
                contents.add(content);
            } else if ("tool".equals(role)) {
                fields(message, "role", "tool_call_id", "content");
                String name = toolNames.get(message.getString("tool_call_id"));
                if (name == null) {
                    throw unsupported();
                }
                JSONObject response = new JSONObject();
                response.put("result", text(message));
                JSONObject functionResponse = new JSONObject();
                functionResponse.put("name", name);
                functionResponse.put("response", response);
                JSONObject part = new JSONObject();
                part.put("functionResponse", functionResponse);
                JSONArray parts = new JSONArray();
                parts.add(part);
                JSONObject content = new JSONObject();
                content.put("role", "user");
                content.put("parts", parts);
                contents.add(content);
            } else {
                throw unsupported();
            }
        }
        JSONObject request = new JSONObject();
        request.put("contents", contents);
        if (!system.isEmpty()) {
            JSONObject part = new JSONObject();
            part.put("text", system.toString());
            JSONObject instruction = new JSONObject();
            JSONArray parts = new JSONArray();
            parts.add(part);
            instruction.put("parts", parts);
            request.put("systemInstruction", instruction);
        }
        JSONObject config = new JSONObject();
        if (input.containsKey("temperature")) {
            config.put("temperature", input.get("temperature"));
        }
        if (input.containsKey("top_p")) {
            config.put("topP", input.get("top_p"));
        }
        if (input.containsKey("max_tokens")) {
            config.put("maxOutputTokens", input.get("max_tokens"));
        }
        if (input.containsKey("stop")) {
            config.put("stopSequences", input.get("stop"));
        }
        if (!config.isEmpty()) {
            request.put("generationConfig", config);
        }
        JSONArray tools = input.getJSONArray("tools");
        if (tools != null) {
            JSONArray declarations = new JSONArray();
            for (Object item : tools) {
                if (!(item instanceof JSONObject tool) || !"function".equals(tool.getString("type"))) {
                    throw unsupported();
                }
                JSONObject function = tool.getJSONObject("function");
                if (function == null) {
                    throw unsupported();
                }
                JSONObject declaration = new JSONObject();
                declaration.put("name", function.getString("name"));
                if (function.containsKey("description")) {
                    declaration.put("description", function.get("description"));
                }
                declaration.put("parameters", function.get("parameters"));
                declarations.add(declaration);
            }
            JSONObject wrapper = new JSONObject();
            wrapper.put("functionDeclarations", declarations);
            JSONArray wrapped = new JSONArray();
            wrapped.add(wrapper);
            request.put("tools", wrapped);
        }
        return request;
    }

    @Override
    protected JSONObject response(ForwardContext context, JSONObject upstream) {
        JSONArray candidates = upstream.getJSONArray("candidates");
        if (candidates == null || candidates.isEmpty()) {
            throw UpstreamErrors.from(502, null);
        }
        JSONObject candidate = candidates.getJSONObject(0);
        JSONObject content = candidate.getJSONObject("content");
        JSONArray parts = content == null ? null : content.getJSONArray("parts");
        StringBuilder text = new StringBuilder();
        JSONArray calls = new JSONArray();
        if (parts != null) {
            for (Object item : parts) {
                if (!(item instanceof JSONObject part)) {
                    continue;
                }
                if (part.getString("text") != null) {
                    text.append(part.getString("text"));
                }
                JSONObject functionCall = part.getJSONObject("functionCall");
                if (functionCall != null) {
                    JSONObject function = new JSONObject();
                    function.put("name", functionCall.getString("name"));
                    function.put("arguments", JSON.toJSONString(functionCall.get("args")));
                    JSONObject call = new JSONObject();
                    call.put("id", "call_" + calls.size());
                    call.put("type", "function");
                    call.put("function", function);
                    calls.add(call);
                }
            }
        }
        JSONObject raw = upstream.getJSONObject("usageMetadata");
        String reason = candidate.getString("finishReason");
        return openAi(context, text.toString(), calls,
                "MAX_TOKENS".equals(reason) ? "length" : calls.isEmpty() ? "stop" : "tool_calls",
                raw == null ? null : usage(raw.getLong("promptTokenCount"), raw.getLong("candidatesTokenCount")));
    }

    @Override
    public Flux<ServerSentEvent<String>> stream(ForwardContext context) {
        JSONObject input = JSON.parseObject(context.getBody());
        if (input == null) {
            return Flux.error(unsupported());
        }
        JSONObject outbound = request(context, input);
        String streamUrl = url(context).replace(":generateContent", ":streamGenerateContent?alt=sse");
        return Flux.defer(() -> {
            AtomicBoolean finished = new AtomicBoolean();
            AtomicBoolean started = new AtomicBoolean();
            AtomicInteger toolIndex = new AtomicInteger();
            return webClient.post()
                    .uri(streamUrl)
                    .header("x-goog-api-key", context.getApiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.TEXT_EVENT_STREAM)
                    .bodyValue(JSON.toJSONString(outbound))
                    .retrieve()
                    .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                    .flatMapIterable(event -> {
                        JSONObject payload = JSON.parseObject(event.data());
                        if (payload == null) {
                            return List.<ServerSentEvent<String>>of();
                        }
                        List<ServerSentEvent<String>> events = new ArrayList<>();
                        if (started.compareAndSet(false, true)) {
                            JSONObject role = new JSONObject();
                            role.put("role", "assistant");
                            events.add(chunk(context, role, null, null));
                        }
                        JSONArray candidates = payload.getJSONArray("candidates");
                        if (candidates != null && !candidates.isEmpty()) {
                            JSONObject candidate = candidates.getJSONObject(0);
                            JSONObject content = candidate.getJSONObject("content");
                            JSONArray parts = content == null ? null : content.getJSONArray("parts");
                            if (parts != null) {
                                for (Object item : parts) {
                                    if (!(item instanceof JSONObject part)) {
                                        continue;
                                    }
                                    JSONObject delta = new JSONObject();
                                    if (part.getString("text") != null) {
                                        delta.put("content", part.getString("text"));
                                    } else if (part.getJSONObject("functionCall") != null) {
                                        JSONObject call = part.getJSONObject("functionCall");
                                        JSONObject function = new JSONObject();
                                        function.put("name", call.getString("name"));
                                        function.put("arguments", JSON.toJSONString(call.get("args")));
                                        JSONObject tool = new JSONObject();
                                        tool.put("index", toolIndex.getAndIncrement());
                                        tool.put("type", "function");
                                        tool.put("function", function);
                                        JSONArray calls = new JSONArray();
                                        calls.add(tool);
                                        delta.put("tool_calls", calls);
                                    } else {
                                        continue;
                                    }
                                    events.add(chunk(context, delta, null, null));
                                }
                            }
                            String reason = candidate.getString("finishReason");
                            if (reason != null) {
                                finished.set(true);
                                events.add(chunk(context, new JSONObject(),
                                        "MAX_TOKENS".equals(reason) ? "length" : "stop", null));
                            }
                        }
                        JSONObject metadata = payload.getJSONObject("usageMetadata");
                        if (metadata != null) {
                            JSONObject usage = usage(metadata.getLong("promptTokenCount"),
                                    metadata.getLong("candidatesTokenCount"));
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
