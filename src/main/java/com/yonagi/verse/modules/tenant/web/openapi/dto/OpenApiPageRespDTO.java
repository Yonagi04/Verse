package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * OpenAPI 统一标准分页响应包装。
 *
 * @param <T> 列表元素类型
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiPageRespDTO<T> {

    /** 当前页码（从 1 开始）。 */
    private Integer page;

    /** 每页条数。 */
    private Integer size;

    /** 总记录数。 */
    private Long total;

    /** 总页数。 */
    private Long totalPages;

    /** 当前页数据列表（无结果为空集合，永不为 null）。 */
    private List<T> items;
}
