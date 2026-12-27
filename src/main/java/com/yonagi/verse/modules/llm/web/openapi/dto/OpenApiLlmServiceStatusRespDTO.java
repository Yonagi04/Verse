package com.yonagi.verse.modules.llm.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OpenAPI 模型服务启停状态切换响应体。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiLlmServiceStatusRespDTO {

    /** 模型服务唯一标识（字符串化大整数）。 */
    private String serviceId;

    /** 切换后的启用状态（true=已启用，false=已停用）。 */
    private Boolean enabled;
}
