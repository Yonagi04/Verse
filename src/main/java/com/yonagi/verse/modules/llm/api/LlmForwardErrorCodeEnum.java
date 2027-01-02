package com.yonagi.verse.modules.llm.api;

import com.yonagi.verse.common.convention.errorcode.IErrorCode;

/**
 * LLM 转发链路错误码（对外为 OpenAI 兼容格式，沿用 A/B/C 规范）
 *
 * @author Yonagi
 */
public enum LlmForwardErrorCodeEnum implements IErrorCode {

    MODEL_NOT_FOUND("A000800", "模型不存在"),
    API_KEY_INVALID("A000801", "API Key 无效或已吊销"),
    RATE_LIMIT_EXCEEDED("A000802", "请求过于频繁"),
    MODEL_CIRCUIT_OPEN("A000803", "模型已熔断"),
    MODEL_NOT_CONFIGURED("A000804", "模型未配置"),
    UPSTREAM_TIMEOUT("A000805", "上游超时"),
    REQUEST_TOO_LARGE("A000806", "请求体过大"),
    CAPABILITY_UNSUPPORTED("A000807", "模型不支持该操作"),
    OUTPUT_TOKEN_LIMIT_INVALID("A000808", "输出 Token 数必须为正整数且不能超过 API 转发输出上限"),
    // 注：A000809 已由 BaseErrorCode.COST_LIMIT_EXCEEDED / CostBudgetErrorCodeEnum.LIMIT_EXCEEDED 占用
    SMART_ROUTING_DISABLED("A000810", "当前租户未开启智能模型路由"),
    ROUTE_PARAM_INVALID("A000811", "智能路由参数或策略无效"),
    ROUTE_GROUP_NOT_FOUND("A000812", "指定的自定义路由组不存在"),
    ROUTE_GROUP_DISABLED("A000813", "指定的路由组已停用"),
    RESPONSE_CHAIN_RATE_LIMITED("A000814", "当前响应链绑定模型触发限流，请按 Retry-After 稍后重试"),
    RESPONSE_CHAIN_NOT_FOUND("A000815", "previous_response_id 对应会话映射不存在或已过期，请移除 previous_response_id 重建新会话"),
    RESPONSE_CHAIN_MODEL_UNAVAILABLE("A000816", "previous_response_id 对应原模型当前不可用，请移除 previous_response_id 重建新会话"),

    FORWARD_FAILED("B000800", "转发失败"),
    ROUTER_FAILED("B000801", "路由判定失败"),
    UPSTREAM_CAPACITY_EXCEEDED("B000802", "上游执行容量已满或服务正在关闭"),

    UPSTREAM_ERROR("C000800", "上游模型返回错误"),
    ;

    private final String code;
    private final String message;

    LlmForwardErrorCodeEnum(String code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public String code() {
        return code;
    }

    @Override
    public String message() {
        return message;
    }
}
