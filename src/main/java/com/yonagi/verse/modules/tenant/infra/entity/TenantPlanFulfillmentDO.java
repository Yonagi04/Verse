package com.yonagi.verse.modules.tenant.infra.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 租户套餐付费履约幂等账本实体（对应 {@code t_tenant_plan_fulfillment}，按 A-08 适配不设逻辑删除）。
 */
@Data
@TableName("t_tenant_plan_fulfillment")
public class TenantPlanFulfillmentDO {

    /** 自增主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 关联商户支付订单号（严格单次履约与退款阻断唯一键）。 */
    private String orderNo;

    /** 履约记录状态：FULFILLED / ABORTED_FOR_REFUND。 */
    private String status;

    /** 目标团队租户业务 ID。 */
    private Long tenantId;

    /** 发起支付的管理员用户 ID。 */
    private Long operatorId;

    /** 履约类型：UPGRADE / RENEW。 */
    private String orderType;

    /** 履约前租户生效套餐等级。 */
    private String fromPlanTier;

    /** 履约后目标套餐等级。 */
    private String targetPlanTier;

    /** 计费周期：MONTHLY / YEARLY。 */
    private String billingCycle;

    /** 履约前套餐到期时间（可空）。 */
    private LocalDateTime previousExpireAt;

    /** 履约后新套餐到期时间。 */
    private LocalDateTime newExpireAt;

    /** 本次履约写入后的租户套餐并发版本号。 */
    private Long appliedPlanVersion;

    /** 履约完成时间。 */
    private LocalDateTime createTime;
}
