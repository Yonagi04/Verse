package com.yonagi.verse.modules.llm.infra.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 自定义命名路由组显式候选模型关联实体。
 */
@Data
@TableName("t_llm_route_group_model")
public class LlmRouteGroupModelDO {

    /** 自增主键。 */
    private Long id;

    /** 归属租户业务 ID（与 t_llm_route_policy.tenant_id 一致）。 */
    private Long tenantId;

    /** 路由组策略业务 ID（关联 t_llm_route_policy.policy_id）。 */
    private Long policyId;

    /** LLM 服务业务 ID（关联 t_llm_service.service_id）。 */
    private Long serviceId;

    /** 创建时间。 */
    private LocalDateTime createTime;
}
