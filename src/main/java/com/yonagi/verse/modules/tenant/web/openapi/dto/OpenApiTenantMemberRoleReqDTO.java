package com.yonagi.verse.modules.tenant.web.openapi.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * OpenAPI 变更租户成员角色请求参数（仅支持设置为 ADMIN 或 MEMBER，超管交接不在首期开放）。
 */
@Data
public class OpenApiTenantMemberRoleReqDTO {

    /** 目标角色：ADMIN / MEMBER。 */
    @NotBlank(message = "目标角色不能为空")
    @Pattern(regexp = "^(ADMIN|MEMBER)$", message = "目标角色仅支持 ADMIN 或 MEMBER")
    private String role;
}
