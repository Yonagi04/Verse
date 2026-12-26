package com.yonagi.verse.modules.openapi.web.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 控制台 OpenAPI 权限 Scope 目录与推荐预设响应 DTO（前后端单一真相源）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiScopeCatalogRespDTO {

    /** 全量可用权限 Scope 明细列表（按规范枚举顺序）。 */
    private List<ScopeItemDTO> scopes;

    /** 推荐权限预设模板列表。 */
    private List<PresetDTO> presets;

    /** 单把密钥允许绑定的租户白名单数量上限。 */
    private Integer maxAllowedTenants;

    /** 单个权限 Scope 元数据。 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ScopeItemDTO {

        /** 标准 Scope 编码（如 {@code tenant:read}）。 */
        private String code;

        /** 所属领域分组标识。 */
        private String group;

        /** 面向用户的中文短标题。 */
        private String label;

        /** 权限覆盖范围中文说明。 */
        private String description;

        /** 是否包含写操作权限。 */
        private Boolean write;
    }

    /** 推荐权限预设模板。 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PresetDTO {

        /** 预设唯一编码。 */
        private String code;

        /** 预设中文标题。 */
        private String label;

        /** 预设适用场景说明。 */
        private String description;

        /** 预设包含的标准 Scope 编码列表。 */
        private List<String> scopes;
    }
}
