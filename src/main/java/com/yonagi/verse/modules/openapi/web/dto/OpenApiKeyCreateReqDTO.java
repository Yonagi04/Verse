package com.yonagi.verse.modules.openapi.web.dto;

import com.yonagi.verse.modules.openapi.domain.OpenApiKeyScopeCodec;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 创建 OpenAPI 密钥请求参数。
 */
@Data
public class OpenApiKeyCreateReqDTO {

    /** 密钥名称（用户自定义备注，1~64 字符）。 */
    @NotBlank(message = "密钥名称不能为空")
    @Size(max = 64, message = "密钥名称不能超过64个字符")
    private String name;

    /** 有效期策略：ONE_MONTH / THREE_MONTHS / SIX_MONTHS / ONE_YEAR / NEVER。 */
    @NotBlank(message = "请选择密钥有效期")
    private String expiryPolicy;

    /**
     * 细粒度权限 Scope 编码列表（过渡期省略且不传租户白名单时兼容历史全权；显式传空数组将被拒绝）。
     */
    @Size(max = OpenApiKeyScopeCodec.MAX_RAW_SCOPES, message = "权限 Scope 数量超出上限")
    private List<String> scopes;

    /**
     * 允许访问的租户 ID 白名单（字符串化 Snowflake ID；省略表示不限本人已加入租户，显式传空数组将被拒绝，最多 20 个）。
     */
    @Size(max = OpenApiKeyScopeCodec.MAX_ALLOWED_TENANTS, message = "租户白名单最多支持20个租户")
    private List<String> allowedTenantIds;
}
