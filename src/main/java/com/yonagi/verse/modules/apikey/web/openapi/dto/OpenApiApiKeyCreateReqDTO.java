package com.yonagi.verse.modules.apikey.web.openapi.dto;

import com.yonagi.verse.modules.apikey.api.CostLimitPatch;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * OpenAPI 创建 LLM API Key 请求体。
 *
 * <p>{@code expiresAt} 不使用 Bean Validation {@code @Future}，由 {@code ApiKeyService}
 * 统一校验并输出精确领域错误码 {@code A000600}。</p>
 */
@Data
public class OpenApiApiKeyCreateReqDTO {

    /** Key 备注名称（1~32 字符）。 */
    @NotBlank(message = "API Key 备注名不能为空")
    @Size(max = 32, message = "API Key 备注名长度不能超过 32 个字符")
    private String name;

    /** 过期时间（ISO-8601 带时区字符串；为空表示永不过期）。 */
    private OffsetDateTime expiresAt;

    /** Key 级每分钟请求数上限（RPM；空或 0 表示不限）。 */
    @Min(value = 0, message = "RPM 不能为负数")
    private Integer rpm;

    /** Key 级每分钟 Token 数上限（TPM；空或 0 表示不限）。 */
    @Min(value = 0, message = "TPM 不能为负数")
    private Integer tpm;

    /** 可选成本预算配置补丁（省略或为空表示不开启）。 */
    private CostLimitPatch costLimit;
}
