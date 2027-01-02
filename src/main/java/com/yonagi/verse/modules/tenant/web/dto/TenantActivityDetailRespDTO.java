package com.yonagi.verse.modules.tenant.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.List;

/** 租户动态可展示的详情，未出现在当前事件中的字段省略。 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TenantActivityDetailRespDTO {
    /** 发生变更的业务字段。 */
    private List<String> changedFields;
    /** 成员加入租户的方式。 */
    private String joinSource;
    /** 成员变更前的角色。 */
    private String oldRole;
    /** 成员变更后的角色。 */
    private String newRole;
    /** 邀请启用或停用后的状态。 */
    private String status;
    /** 邀请的过期时间快照。 */
    private String expiresAt;
    /** 命中的预算周期。 */
    private String period;
    /** 命中周期的起点。 */
    private String periodStart;
    /** 命中周期的结束时间。 */
    private String periodEnd;
    /** 触发预算限制的时间。 */
    private String triggeredAt;
    /** 客户端可重试的时间。 */
    private String retryAt;
    /** 模型提供商标识。 */
    private String provider;
    /** 配置的上游模型名称。 */
    private String modelName;
    /** 模型访问凭据是否发生变更。 */
    private Boolean credentialChanged;
    /** 变更前的租户套餐等级。 */
    private String oldPlan;
    /** 变更后的租户套餐等级。 */
    private String newPlan;
    /** 续费的租户套餐等级。 */
    private String plan;
    /** 计费周期（MONTHLY / YEARLY）。 */
    private String billingCycle;
    /** 关联的支付订单号。 */
    private String orderNo;
    /** 生效后的租户套餐到期时间。 */
    private String planExpireAt;
    /** 关联自动续费订阅号。 */
    private String subscriptionNo;
    /** 降级、解绑或扣款失败原因码。 */
    private String reason;
    /** 自定义路由组完整别名（如 auto:coding）。 */
    private String routeAlias;
    /** 自定义路由组展示名称。 */
    private String displayName;
    /** 自定义路由组绑定的候选模型数量。 */
    private Integer modelCount;
}
