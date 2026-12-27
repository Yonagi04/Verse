package com.yonagi.verse.modules.llm.web.openapi.dto;

import com.yonagi.verse.modules.llm.api.PricingConfigReqDTO;
import com.yonagi.verse.modules.llm.web.dto.CapabilityBindingReqDTO;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import lombok.ToString;
import org.hibernate.validator.constraints.Length;

import java.util.List;
import java.util.Map;

/**
 * OpenAPI 注册模型服务请求体（排除上游明文 {@code apiKey} 的 {@code toString()}，且不含模型成本预算写配置）。
 */
@Data
@ToString(exclude = "apiKey")
public class OpenApiLlmServiceCreateReqDTO {

    /** 模型注册别名（租户内唯一，最多 20 字符）。 */
    @NotBlank(message = "模型注册名称不能为空")
    @Length(max = 20, message = "模型注册名称不能超过 20 个字")
    private String name;

    /** 模型供应商标识（如 openai、anthropic、deepseek）。 */
    @NotBlank(message = "供应商不能为空")
    private String provider;

    /** 供应商 API 基础地址。 */
    private String apiUrl;

    /** 供应商侧调用密钥（凭证模式为 API_KEY 时必填，服务端 AES 加密存储）。 */
    private String apiKey;

    /** 凭证模式（API_KEY、NONE 或 AWS_CHAIN；省略默认 API_KEY）。 */
    private String credentialMode;

    /** 无敏感信息的协议专用供应商配置。 */
    private Map<String, String> providerSettings;

    /** 显式启用的模型能力及上游协议绑定（省略按默认 Chat 行为处理）。 */
    private List<CapabilityBindingReqDTO> capabilities;

    /** 供应商侧实际模型名称。 */
    @NotBlank(message = "供应商提供的模型名称不能为空")
    private String modelName;

    /** 模型简介（最多 100 字符）。 */
    @Length(max = 100, message = "模型介绍不能超过 100 个字符")
    private String description;

    /** 模型级每分钟请求数上限（RPM；空或 0 表示不限）。 */
    @Min(value = 0, message = "RPM 不能小于 0")
    private Integer rpm;

    /** 模型级每分钟 Token 数上限（TPM；空或 0 表示不限）。 */
    @Min(value = 0, message = "TPM 不能小于 0")
    private Integer tpm;

    /** 关联的模型标签编码列表。 */
    private List<String> tagCodes;

    /** 上下文窗口 Token 上限。 */
    @Min(value = 1, message = "上下文窗口必须大于 0")
    private Long contextWindow;

    /** API 转发单次输出 Token 上限（为空表示不限制）。 */
    @Min(value = 1, message = "API 转发输出上限必须大于 0")
    private Long maxOutputTokens;

    /** 可选定价配置。 */
    private PricingConfigReqDTO pricing;
}
