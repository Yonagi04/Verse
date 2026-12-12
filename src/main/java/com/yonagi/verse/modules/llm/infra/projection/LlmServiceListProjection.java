package com.yonagi.verse.modules.llm.infra.projection;

import lombok.Data;
import lombok.experimental.Accessors;

/**
 * 租户 LLM 服务分页列表查询投影。
 */
@Data
@Accessors(chain = true)
public class LlmServiceListProjection {

    /** 服务业务 ID。 */
    private Long serviceId;

    /** 服务别名。 */
    private String name;

    /** 厂商侧模型名称。 */
    private String modelName;

    /** 模型提供商编码。 */
    private String provider;

    /** 模型描述。 */
    private String description;

    /** 服务状态（0=禁用，1=启用）。 */
    private Integer status;

    /** 创建者用户名。 */
    private String createdByUsername;

    /** 上下文窗口大小。 */
    private Long contextWindow;

    /** 普通 API 转发最大输出 Token 限制。 */
    private Long maxOutputTokens;

    /** 计费模式状态（UNPRICED/TOKEN/REQUEST）。 */
    private String billingStatus;

    /** 计费币种。 */
    private String currency;
}
