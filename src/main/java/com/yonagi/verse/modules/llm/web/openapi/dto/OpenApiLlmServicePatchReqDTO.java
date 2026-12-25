package com.yonagi.verse.modules.llm.web.openapi.dto;

import com.yonagi.verse.modules.llm.api.PricingConfigReqDTO;
import com.yonagi.verse.modules.llm.web.dto.CapabilityBindingReqDTO;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import lombok.Data;
import lombok.ToString;
import org.hibernate.validator.constraints.Length;

import java.util.List;
import java.util.Map;

/**
 * OpenAPI 局部更新模型服务请求体（PATCH 语义；排除 {@code apiKey} 的 {@code toString()}，不含模型成本预算写配置）。
 *
 * <p>省略字段表示保持原值；{@code rpm}/{@code tpm}/{@code contextWindow}/{@code maxOutputTokens} 传 {@code 0}
 * 与 {@code fallbackServiceId} 传 {@code "0"} 表示显式清除对应配置。</p>
 */
@Data
@ToString(exclude = "apiKey")
public class OpenApiLlmServicePatchReqDTO {

    /** 模型注册别名（留空不修改，最多 20 字符）。 */
    @Length(max = 20, message = "模型注册名称不能超过 20 个字")
    private String name;

    /** 供应商 API 基础地址（留空不修改）。 */
    private String apiUrl;

    /** 新的供应商侧调用密钥（留空不修改，切勿回传脱敏值）。 */
    private String apiKey;

    /** 凭证模式（为空不修改）。 */
    private String credentialMode;

    /** 无敏感信息的协议专用供应商配置（为空不修改）。 */
    private Map<String, String> providerSettings;

    /** 替换全部能力绑定（为空不修改）。 */
    private List<CapabilityBindingReqDTO> capabilities;

    /** 供应商侧实际模型名称（留空不修改）。 */
    private String modelName;

    /** 模型简介（null 不修改，空白清空，最多 100 字符）。 */
    @Length(max = 100, message = "模型介绍不能超过 100 个字符")
    private String description;

    /** 模型级 RPM 上限（null 不修改，0 清除限制，正数设置上限）。 */
    @Min(value = 0, message = "RPM 不能为负数")
    private Integer rpm;

    /** 模型级 TPM 上限（null 不修改，0 清除限制，正数设置上限）。 */
    @Min(value = 0, message = "TPM 不能为负数")
    private Integer tpm;

    /** 备用模型服务 ID（字符串化大整数；null 不修改，"0" 清除备用降级，正整数字符串设置备用模型）。 */
    @Pattern(regexp = "^[0-9]{1,19}$", message = "备用模型 ID 必须为非负整数")
    private String fallbackServiceId;

    /** 关联的模型标签编码列表（null 不修改，空数组清空全部标签）。 */
    private List<String> tagCodes;

    /** 上下文窗口 Token 上限（null 不修改，0 清除，正数设置）。 */
    @Min(value = 0, message = "上下文窗口不能为负数")
    private Long contextWindow;

    /** API 转发单次输出 Token 上限（null 不修改，0 清除，正数设置）。 */
    @Min(value = 0, message = "API 转发输出上限不能为负数")
    private Long maxOutputTokens;

    /** 定价配置（null 不修改，关闭或创建新版本）。 */
    private PricingConfigReqDTO pricing;
}
