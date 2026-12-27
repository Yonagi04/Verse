package com.yonagi.verse.modules.openapi.web.dto;

import lombok.Data;

import java.util.List;

/**
 * OpenAPI 密钥分页列表响应数据。
 */
@Data
public class OpenApiKeyPageRespDTO {

    /** 当前页脱敏密钥列表。 */
    private List<OpenApiKeyItemRespDTO> items;

    /** 当前筛选条件下的总记录数。 */
    private Long total;

    /** 总页数。 */
    private Long totalPages;

    /** 当前页码（从 1 开始）。 */
    private Integer page;

    /** 每页条数。 */
    private Integer pageSize;

    /** 当前用户有效且未过期的活跃密钥数量。 */
    private Long activeCount;

    /** 单用户允许持有的活跃密钥上限。 */
    private Integer maxActiveLimit;
}
