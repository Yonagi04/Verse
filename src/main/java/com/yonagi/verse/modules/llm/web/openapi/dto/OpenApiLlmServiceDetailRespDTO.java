package com.yonagi.verse.modules.llm.web.openapi.dto;

import com.yonagi.verse.modules.llm.api.PricingConfigRespDTO;
import com.yonagi.verse.modules.llm.web.dto.CapabilityBindingReqDTO;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * OpenAPI 模型服务详情响应体（上游调用密钥永远脱敏为 {@code maskedApiKey}）。
 */
@Data
public class OpenApiLlmServiceDetailRespDTO {

    /** 模型服务唯一标识（字符串化大整数）。 */
    private String serviceId;

    /** 模型注册别名。 */
    private String name;

    /** 模型供应商标识。 */
    private String provider;

    /** 供应商 API 基础地址。 */
    private String apiUrl;

    /** 脱敏后的供应商 API Key（永不返回明文）。 */
    private String maskedApiKey;

    /** 凭证模式（API_KEY、NONE 或 AWS_CHAIN）。 */
    private String credentialMode;

    /** 无敏感信息的协议专用供应商配置。 */
    private Map<String, String> providerSettings;

    /** 模型能力及上游协议绑定列表。 */
    private List<CapabilityBindingReqDTO> capabilities;

    /** 供应商侧实际模型名称。 */
    private String modelName;

    /** 模型简介。 */
    private String description;

    /** 服务状态枚举：{@code ENABLED}（启用）或 {@code DISABLED}（停用）。 */
    private String status;

    /** 是否处于启用状态。 */
    private Boolean enabled;

    /** 模型级每分钟请求数上限（RPM；为空表示不限）。 */
    private Integer rateLimitRpm;

    /** 模型级每分钟 Token 数上限（TPM；为空表示不限）。 */
    private Integer rateLimitTpm;

    /** 备用降级模型服务 ID（字符串化大整数；为空表示无降级）。 */
    private String fallbackServiceId;

    /** 创建者用户名。 */
    private String createdByUsername;

    /** 创建时间（上海时区秒级 ISO-8601）。 */
    private String createdAt;

    /** 关联的模型标签编码列表。 */
    private List<String> tagCodes;

    /** 上下文窗口 Token 上限。 */
    private Long contextWindow;

    /** API 转发单次输出 Token 上限。 */
    private Long maxOutputTokens;

    /** 当前生效的定价配置。 */
    private PricingConfigRespDTO pricing;
}
