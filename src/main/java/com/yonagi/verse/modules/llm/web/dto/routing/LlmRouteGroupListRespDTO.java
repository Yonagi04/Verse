package com.yonagi.verse.modules.llm.web.dto.routing;

import lombok.Data;

import java.util.List;

/**
 * 租户自定义命名路由组列表与套餐配额概览响应 DTO。
 */
@Data
public class LlmRouteGroupListRespDTO {

    /** 当前租户套餐是否具备智能模型路由权益。 */
    private boolean entitled;

    /** 平台级智能模型路由总开关状态。 */
    private boolean globalEnabled;

    /** 租户智能路由功能总开关状态（关闭后所有默认与自定义组均不可用）。 */
    private boolean routingMasterEnabled;

    /** 当前租户已创建的自定义命名路由组总数。 */
    private int usedCount;

    /** 当前套餐允许创建的自定义命名路由组上限（FREE=0 / STANDARD=5 / PREMIUM=20）。 */
    private int maxCount;

    /** 自定义命名路由组列表（按别名升序）。 */
    private List<LlmRouteGroupItemRespDTO> groups;
}
