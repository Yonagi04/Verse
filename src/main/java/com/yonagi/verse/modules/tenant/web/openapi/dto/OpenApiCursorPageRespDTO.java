package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * OpenAPI 统一游标分页响应包装。
 *
 * @param <T> 列表元素类型
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiCursorPageRespDTO<T> {

    /** 当前页数据列表（无结果为空集合，永不为 null）。 */
    private List<T> items;

    /** 下一页游标（无更多数据时为 null）。 */
    private String nextCursor;

    /** 是否还有更多数据。 */
    private Boolean hasMore;
}
