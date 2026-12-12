package com.yonagi.verse.modules.llm.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Aggregates OpenAI-compatible chat-completion SSE chunks into a response shaped like a
 * non-streaming chat completion. One instance belongs to one stream subscription.
 */
public final class StreamResponseAccumulator {

    private static final String DONE = "[DONE]";

    private final boolean captureResponse;
    private final Map<String, Object> metadata = new LinkedHashMap<>();
    private final Map<Integer, ChoiceAccumulator> choices = new TreeMap<>();

    private JSONObject usage;
    private String usageKey;
    private boolean validResponseChunk;
    /** 协议结束标记独立于本地下游订阅是否正常结束。 */
    private boolean protocolEnded;
    /** 错误帧使后续结束标记不能成为成功证据。 */
    private boolean failed;
    /** 任何已收到的事件都禁止把后续失败重新解释为请求未发送。 */
    private boolean receivedEvent;

    public StreamResponseAccumulator(boolean captureResponse) {
        this.captureResponse = captureResponse;
    }

    /**
     * Observes one SSE data payload and preserves the protocol completion marker.
     */
    public synchronized void accept(String data) {
        accept(null, data);
    }

    public synchronized void accept(String event, String data) {
        receivedEvent = true;
        if (protocolEnded) {
            return;
        }
        if ("error".equals(event)) {
            failed = true;
        }
        if (!hasText(data)) {
            return;
        }
        if (DONE.equals(data.trim())) {
            protocolEnded = true;
            return;
        }

        JSONObject chunk;
        try {
            chunk = JSON.parseObject(data);
        } catch (Exception ignored) {
            return;
        }
        if (chunk == null) {
            return;
        }
        if (chunk.get("error") != null || "error".equals(chunk.get("type"))) {
            failed = true;
        }
        if (failed) {
            return;
        }

        Object chunkUsageValue = chunk.get("usage");
        String chunkUsageKey = "usage";
        if (chunkUsageValue == null) {
            chunkUsageValue = chunk.get("usageMetadata");
            chunkUsageKey = "usageMetadata";
        }
        if (chunkUsageValue != null) {
            if (chunkUsageValue instanceof JSONObject chunkUsage && !chunkUsage.isEmpty()) {
                usage = chunkUsage;
                usageKey = chunkUsageKey;
            } else if (!(chunkUsageValue instanceof JSONObject)) {
                // 保留“出现但格式非法”的事实，确保专用解析器返回 unavailable，而不是当作缺失。
                usage = new JSONObject();
                usage.put("_malformed", chunkUsageValue);
                usageKey = chunkUsageKey;
            }
        }

        if (!captureResponse) {
            return;
        }

        JSONArray chunkChoices = chunk.getJSONArray("choices");
        boolean recognized = containsAny(chunk, "id", "created", "model", "system_fingerprint",
                "service_tier", "usage", "usageMetadata") || chunkChoices != null;
        if (!recognized) {
            return;
        }
        validResponseChunk = true;

        copyMetadata(chunk, "id");
        copyMetadata(chunk, "created");
        copyMetadata(chunk, "model");
        copyMetadata(chunk, "system_fingerprint");
        copyMetadata(chunk, "service_tier");

        if (chunkChoices == null) {
            return;
        }
        for (int i = 0; i < chunkChoices.size(); i++) {
            JSONObject choice = chunkChoices.getJSONObject(i);
            if (choice == null) {
                continue;
            }
            Integer index = choice.getInteger("index");
            int choiceIndex = index == null ? i : index;
            choices.computeIfAbsent(choiceIndex, ChoiceAccumulator::new).accept(choice);
        }
    }

    public JSONObject usage() {
        return usage;
    }

    /** 只认可已收到的协议结束标记，不以连接关闭推断执行完成。 */
    public synchronized boolean completed() {
        return protocolEnded && !failed;
    }

    public synchronized boolean protocolEnded() {
        return protocolEnded;
    }

    public synchronized boolean failed() {
        return failed;
    }

    /** 取消可跨线程发生，终态一次性取得用量与结束证据，避免不一致的快照。 */
    public synchronized Snapshot snapshot() {
        return new Snapshot(usageEnvelope(), usage, buildResponseJson(), completed(), receivedEvent);
    }

    public record Snapshot(JSONObject envelope, JSONObject usage, String response, boolean completed, boolean receivedEvent) {}

    /** 返回仅包含终态 usage 子对象的完整 envelope，供 shape-aware registry 选择解析器。 */
    public JSONObject usageEnvelope() {
        if (usage == null || usageKey == null) {
            return null;
        }
        JSONObject envelope = new JSONObject();
        envelope.put(usageKey, usage);
        return envelope;
    }

    /**
     * Builds an immutable JSON string for MQ publication, or {@code null} if no valid response
     * chunk was observed (or response capture was disabled).
     */
    public String buildResponseJson() {
        if (!captureResponse || !validResponseChunk) {
            return null;
        }

        JSONObject response = new JSONObject();
        metadata.forEach(response::put);
        response.put("object", "chat.completion");

        JSONArray responseChoices = new JSONArray();
        choices.values().forEach(choice -> responseChoices.add(choice.toJson()));
        response.put("choices", responseChoices);
        if (usage != null && usageKey != null) {
            response.put(usageKey, usage);
        }
        return JSON.toJSONString(response);
    }

    private void copyMetadata(JSONObject chunk, String key) {
        if (chunk.containsKey(key)) {
            metadata.put(key, chunk.get(key));
        }
    }

    private boolean containsAny(JSONObject json, String... keys) {
        for (String key : keys) {
            if (json.containsKey(key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static final class ChoiceAccumulator {

        private final int index;
        private final StringBuilder content = new StringBuilder();
        private final StringBuilder refusal = new StringBuilder();
        private final Map<Integer, ToolCallAccumulator> toolCalls = new TreeMap<>();

        private String role;
        private boolean contentSeen;
        private boolean refusalSeen;
        private Object logprobs;
        private String finishReason;

        private ChoiceAccumulator(int index) {
            this.index = index;
        }

        private void accept(JSONObject choice) {
            JSONObject delta = choice.getJSONObject("delta");
            if (delta != null) {
                String deltaRole = delta.getString("role");
                if (hasText(deltaRole)) {
                    role = deltaRole;
                }

                Object deltaContent = delta.get("content");
                if (deltaContent instanceof String text) {
                    contentSeen = true;
                    content.append(text);
                }

                Object deltaRefusal = delta.get("refusal");
                if (deltaRefusal instanceof String text) {
                    refusalSeen = true;
                    refusal.append(text);
                }

                JSONArray deltaToolCalls = delta.getJSONArray("tool_calls");
                if (deltaToolCalls != null) {
                    for (int i = 0; i < deltaToolCalls.size(); i++) {
                        JSONObject toolCall = deltaToolCalls.getJSONObject(i);
                        if (toolCall == null) {
                            continue;
                        }
                        Integer toolIndex = toolCall.getInteger("index");
                        int resolvedIndex = toolIndex == null ? i : toolIndex;
                        toolCalls.computeIfAbsent(resolvedIndex, ignored -> new ToolCallAccumulator())
                                .accept(toolCall);
                    }
                }
            }

            if (choice.containsKey("finish_reason") && choice.get("finish_reason") != null) {
                finishReason = choice.getString("finish_reason");
            }
            if (choice.containsKey("logprobs")) {
                logprobs = choice.get("logprobs");
            }
        }

        private JSONObject toJson() {
            JSONObject message = new JSONObject();
            message.put("role", hasText(role) ? role : "assistant");
            message.put("content", contentSeen ? content.toString() : null);
            if (refusalSeen) {
                message.put("refusal", refusal.toString());
            }
            if (!toolCalls.isEmpty()) {
                JSONArray calls = new JSONArray();
                toolCalls.values().forEach(toolCall -> calls.add(toolCall.toJson()));
                message.put("tool_calls", calls);
            }

            JSONObject choice = new JSONObject();
            choice.put("index", index);
            choice.put("message", message);
            choice.put("finish_reason", finishReason);
            if (logprobs != null) {
                choice.put("logprobs", logprobs);
            }
            return choice;
        }
    }

    private static final class ToolCallAccumulator {

        private final StringBuilder name = new StringBuilder();
        private final StringBuilder arguments = new StringBuilder();

        private String id;
        private String type;
        private boolean functionSeen;

        private void accept(JSONObject toolCall) {
            String toolId = toolCall.getString("id");
            if (hasText(toolId)) {
                id = toolId;
            }
            String toolType = toolCall.getString("type");
            if (hasText(toolType)) {
                type = toolType;
            }

            JSONObject function = toolCall.getJSONObject("function");
            if (function == null) {
                return;
            }
            functionSeen = true;
            String functionName = function.getString("name");
            if (functionName != null) {
                name.append(functionName);
            }
            String functionArguments = function.getString("arguments");
            if (functionArguments != null) {
                arguments.append(functionArguments);
            }
        }

        private JSONObject toJson() {
            JSONObject toolCall = new JSONObject();
            if (id != null) {
                toolCall.put("id", id);
            }
            if (type != null) {
                toolCall.put("type", type);
            }
            if (functionSeen) {
                JSONObject function = new JSONObject();
                function.put("name", name.toString());
                function.put("arguments", arguments.toString());
                toolCall.put("function", function);
            }
            return toolCall;
        }
    }
}
