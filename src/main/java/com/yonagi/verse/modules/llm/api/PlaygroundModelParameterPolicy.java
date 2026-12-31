package com.yonagi.verse.modules.llm.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.errorcode.IErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.util.JsonNumbers;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

/**
 * 模型级 Playground 参数能力提取与范围校验规则（归属模型域 API，供转发层与工作台共同复用）。
 */
public final class PlaygroundModelParameterPolicy {

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private PlaygroundModelParameterPolicy() {
    }

    /** 数值参数范围。 */
    public record ParameterRange(
            /** 允许最小值。 */ double min,
            /** 允许最大值。 */ double max) {
    }

    /** 模型级 Playground 参数能力。 */
    public record ModelCapabilities(
            /** 是否允许系统提示词。 */ boolean system,
            /** 温度范围，null 表示不支持。 */ ParameterRange temperature,
            /** Top-P 范围，null 表示不支持。 */ ParameterRange topP,
            /** 最大输出 Token 上限，null 表示不配置独立上限。 */ Long maxTokens) {
    }

    /** 提取显式能力；非法历史 Token 上限不发布，工作台上限独立于普通 API。 */
    public static ModelCapabilities capabilities(String providerSettings, UpstreamProtocol protocol) {
        if (providerSettings == null || providerSettings.isBlank()) {
            return new ModelCapabilities(true, null, null, null);
        }
        JsonNode explicit = readTree(providerSettings).get("playground");
        if (explicit == null || explicit.isNull()) {
            return new ModelCapabilities(true, null, null, null);
        }
        if (explicit.isTextual()) {
            explicit = readTree(explicit.textValue());
        }
        boolean system = !explicit.path("system").isBoolean() || explicit.path("system").booleanValue();
        double adapterMax = protocol == UpstreamProtocol.ANTHROPIC_MESSAGES
                || protocol == UpstreamProtocol.BEDROCK_CONVERSE ? 1 : 2;
        ParameterRange temperature = range(explicit.get("temperature"), adapterMax);
        ParameterRange topP = range(explicit.get("topP"), 1);
        Long maxTokens = null;
        JsonNode max = explicit.get("maxTokens");
        if (max != null && max.isNumber() && JsonNumbers.isPositiveInteger(max.decimalValue(), Integer.MAX_VALUE)) {
            maxTokens = max.longValue();
        }
        return new ModelCapabilities(system, temperature, topP, maxTokens);
    }

    /** 校验并生成上游参数 Map（适配 Map 形式输入）。 */
    public static Map<String, Object> parameters(Map<String, ?> config, ModelCapabilities caps) {
        Object system = config.get("system");
        if (system != null && !(system instanceof String)) {
            throw invalid();
        }
        return parameters((String) system, decimal(config.get("temperature")),
                decimal(config.get("topP")), decimal(config.get("maxTokens")), caps);
    }

    /** 校验并生成上游参数 Map；Token 必须是能力上界内的精确正整数。 */
    public static Map<String, Object> parameters(String system, BigDecimal temperature,
                                                 BigDecimal topP, BigDecimal maxTokens,
                                                 ModelCapabilities caps) {
        Map<String, Object> parameters = new HashMap<>();
        if (!caps.system() && system != null && !system.isBlank()) {
            throw invalid();
        }
        parameter(parameters, "temperature", temperature, caps.temperature());
        parameter(parameters, "top_p", topP, caps.topP());
        if (maxTokens != null) {
            Long max = caps.maxTokens();
            if (max == null || !JsonNumbers.isPositiveInteger(maxTokens, max)) {
                throw invalid();
            }
            parameters.put("max_tokens", maxTokens.longValue());
        } else if (caps.maxTokens() != null) {
            parameters.put("max_tokens", caps.maxTokens());
        }
        return parameters;
    }

    private static ParameterRange range(JsonNode node, double adapterMax) {
        if (node == null || !node.path("min").isNumber() || !node.path("max").isNumber()) {
            return null;
        }
        double min = Math.max(0, node.get("min").doubleValue());
        double max = Math.min(adapterMax, node.get("max").doubleValue());
        return Double.isFinite(min) && Double.isFinite(max) && min <= max ? new ParameterRange(min, max) : null;
    }

    private static BigDecimal decimal(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            throw invalid();
        }
        return value instanceof BigDecimal exact ? exact : new BigDecimal(value.toString());
    }

    private static void parameter(Map<String, Object> result, String name, BigDecimal value, ParameterRange range) {
        if (value == null) {
            return;
        }
        double candidate = value.doubleValue();
        if (range == null || !Double.isFinite(candidate) || candidate < range.min() || candidate > range.max()) {
            throw invalid();
        }
        result.put(name, candidate);
    }

    private static JsonNode readTree(String json) {
        try {
            return json == null || json.isBlank() ? JSON.createObjectNode() : JSON.readTree(json);
        } catch (JsonProcessingException ex) {
            IllegalStateException diagnostic = new IllegalStateException(ex.getClass().getSimpleName());
            diagnostic.setStackTrace(ex.getStackTrace());
            throw new ServerException("工作台数据读取失败", diagnostic, BaseErrorCode.SERVICE_ERROR);
        }
    }

    private static final IErrorCode INVALID_CONFIG = new IErrorCode() {
        @Override
        public String code() {
            return "A001014";
        }

        @Override
        public String message() {
            return "模型配置非法、参数不支持或超出范围";
        }
    };

    private static final IErrorCode CONTEXT_LIMIT = new IErrorCode() {
        @Override
        public String code() {
            return "A001008";
        }

        @Override
        public String message() {
            return "模型上下文超限";
        }
    };

    /** 返回统一的工作台模型参数非法异常（错误码 {@code A001014}），供跨模块调用复用。 */
    public static ClientException invalidConfigException() {
        return new ClientException(INVALID_CONFIG);
    }

    /** 返回统一的工作台上下文超限异常（错误码 {@code A001008}），与固定模型链路 {@code CONTEXT_LIMIT} 保持契约一致。 */
    public static ClientException contextLimitException() {
        return new ClientException(CONTEXT_LIMIT);
    }

    private static ClientException invalid() {
        return invalidConfigException();
    }
}
