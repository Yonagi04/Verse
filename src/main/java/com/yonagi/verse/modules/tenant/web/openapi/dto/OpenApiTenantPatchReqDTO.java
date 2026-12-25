package com.yonagi.verse.modules.tenant.web.openapi.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.Size;

/**
 * OpenAPI 局部更新租户资料请求参数（显式三态字段跟踪：未提供则保留原值，description 显式传 null/空白则清空）。
 */
public class OpenApiTenantPatchReqDTO {

    /** 待更新的租户名称（传入时必须非空白且不超过 25 字符）。 */
    @Size(max = 25, message = "租户名称不能超过25个字符")
    private String name;

    /** 标记请求 JSON 中是否显式提供了 name 字段。 */
    private boolean namePresent;

    /** 待更新的租户简介（传入 null 或空白字符串表示清空，不超过 200 字符）。 */
    @Size(max = 200, message = "租户描述不能超过200个字符")
    private String description;

    /** 标记请求 JSON 中是否显式提供了 description 字段。 */
    private boolean descriptionPresent;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
        this.namePresent = true;
    }

    @JsonIgnore
    public boolean hasName() {
        return namePresent;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
        this.descriptionPresent = true;
    }

    @JsonIgnore
    public boolean hasDescription() {
        return descriptionPresent;
    }
}
