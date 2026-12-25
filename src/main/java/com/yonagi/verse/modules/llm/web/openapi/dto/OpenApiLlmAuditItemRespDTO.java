package com.yonagi.verse.modules.llm.web.openapi.dto;

import lombok.Data;
import lombok.ToString;

/**
 * OpenAPI 模型调用审计列表项响应体（排除预览文本的 {@code toString()}，防止敏感内容误打日志）。
 */
@Data
@ToString(exclude = {"promptPreview", "responsePreview"})
public class OpenApiLlmAuditItemRespDTO {

    /** 审计记录唯一标识（字符串化大整数）。 */
    private String auditId;

    /** 请求追踪标识。 */
    private String requestId;

    /** 发起调用的用户标识（字符串化大整数）。 */
    private String userId;

    /** 发起调用的用户名。 */
    private String username;

    /** 实际调用的模型别名。 */
    private String model;

    /** 输入 Prompt 预览（Playground 来源自动置空）。 */
    private String promptPreview;

    /** 输出 Response 预览（Playground 来源自动置空）。 */
    private String responsePreview;

    /** 输入 Token 数。 */
    private Integer promptTokens;

    /** 输出 Token 数。 */
    private Integer completionTokens;

    /** 总 Token 数。 */
    private Integer totalTokens;

    /** 调用耗时（毫秒）。 */
    private Integer latencyMs;

    /** 调用状态（SUCCESS / FAIL）。 */
    private String status;

    /** 失败时的错误码。 */
    private String errorCode;

    /** 调用发生时间（上海时区秒级 ISO-8601）。 */
    private String createdAt;
}
