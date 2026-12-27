package com.yonagi.verse.modules.apikey.web.openapi.dto;

import com.yonagi.verse.modules.apikey.api.CostLimitPatch;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * OpenAPI 全量更新 LLM API Key 请求体（PUT 语义）。
 *
 * <p>{@code expiresAt} 不使用 {@code @Future}，允许已过期 Key 原样回传历史过期时间，
 * 同时保证非法过期时间由 {@code ApiKeyService} 返回精确领域错误码 {@code A000600}/{@code A000603}。</p>
 */
@Data
public class OpenApiApiKeyUpdateReqDTO {

    /** Key 备注名称（1~32 字符）。 */
    @NotBlank(message = "API Key 备注名不能为空")
    @Size(max = 32, message = "API Key 备注名长度不能超过 32 个字符")
    private String name;

    /** 过期时间（ISO-8601 带时区字符串；为空表示永不过期，不可早于旧过期时间）。 */
    private OffsetDateTime expiresAt;

    /** Key 级每分钟请求数上限（RPM；空或 0 表示不限）。 */
    @Min(value = 0, message = "RPM 不能为负数")
    private Integer rpm;

    /** Key 级每分钟 Token 数上限（TPM；空或 0 表示不限）。 */
    @Min(value = 0, message = "TPM 不能为负数")
    private Integer tpm;

    /** 可选成本预算配置补丁（省略表示保持原配置）。 */
    private CostLimitPatch costLimit;
}
