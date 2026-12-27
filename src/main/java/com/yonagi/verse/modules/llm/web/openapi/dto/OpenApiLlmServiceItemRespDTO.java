package com.yonagi.verse.modules.llm.web.openapi.dto;

import com.yonagi.verse.modules.llm.web.dto.CapabilityBindingReqDTO;
import lombok.Data;

import java.util.List;

/**
 * OpenAPI 模型服务列表项响应体。
 */
@Data
public class OpenApiLlmServiceItemRespDTO {

    /** 模型服务唯一标识（字符串化大整数）。 */
    private String serviceId;

    /** 模型注册别名。 */
    private String name;

    /** 供应商侧模型名称。 */
    private String modelName;

    /** 模型供应商标识。 */
    private String provider;

    /** 模型简介。 */
    private String description;

    /** 服务状态枚举：{@code ENABLED}（启用）或 {@code DISABLED}（停用）。 */
    private String status;

    /** 是否处于启用状态。 */
    private Boolean enabled;

    /** 创建者用户名。 */
    private String createdByUsername;

    /** 关联的模型标签编码列表。 */
    private List<String> tagCodes;

    /** 上下文窗口 Token 上限。 */
    private Long contextWindow;

    /** API 转发单次输出 Token 上限。 */
    private Long maxOutputTokens;

    /** 计费状态：UNPRICED、TOKEN 或 REQUEST。 */
    private String billingStatus;

    /** 计费币种代码。 */
    private String currency;

    /** 显式启用的模型能力绑定列表。 */
    private List<CapabilityBindingReqDTO> capabilities;
}
