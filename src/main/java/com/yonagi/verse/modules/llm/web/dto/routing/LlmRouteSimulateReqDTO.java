package com.yonagi.verse.modules.llm.web.dto.routing;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 智能模型路由只读模拟（Dry-Run）请求 DTO。
 */
@Data
public class LlmRouteSimulateReqDTO {

    /** 模拟操作协议：CHAT_COMPLETIONS（默认）或 RESPONSES。 */
    private String operation;

    /** 目标路由别名：默认 auto，可选 auto:{balanced,cost,quality,speed} 或自定义命名路由组 auto:&lt;slug&gt;。 */
    @Size(max = 48, message = "目标路由别名长度不能超过 48 字符")
    private String routeAlias;

    /** 模拟用户输入文本。 */
    @NotBlank(message = "模拟用户输入不能为空")
    @Size(max = 65536, message = "模拟用户输入不能超过 65536 字符")
    private String prompt;

    /** 可选系统提示词。 */
    @Size(max = 16384, message = "系统提示词不能超过 16384 字符")
    private String systemPrompt;

    /** 可选临时策略覆盖：BALANCED / COST_FIRST / QUALITY_FIRST / LATENCY_FIRST。 */
    private String strategy;

    /** 是否模拟流式请求。 */
    private Boolean stream;

    /** 是否模拟携带工具调用定义（function calling）。 */
    private Boolean hasTools;

    /** 是否模拟携带图像多模态输入。 */
    private Boolean hasImage;

    /** 是否模拟要求 JSON 结构化输出。 */
    private Boolean structuredOutput;

    /** 可选推理强度参数：low / medium / high。 */
    private String reasoningEffort;

    /** 可选最大输出 Token 上限。 */
    @Min(value = 1, message = "最大输出 Token 上限必须为正整数")
    @Max(value = 1000000, message = "最大输出 Token 上限不能超过 1000000")
    private Integer maxOutputTokens;
}
