package com.yonagi.verse.modules.billing.web.dto;

import lombok.Data;
import lombok.ToString;

/**
 * 支付订单详情响应 DTO。
 */
@Data
public class BillingOrderDetailRespDTO {

    /** 商户业务唯一订单号。 */
    private String orderNo;

    /** 所属团队租户 ID（字符串防精度丢失）。 */
    private String tenantId;

    /** 订单类型：UPGRADE / RENEW。 */
    private String orderType;

    /** 订单来源：MANUAL / AUTO_RENEW_INITIAL / AUTO_RENEW_CYCLE。 */
    private String orderSource;

    /** 关联自动续费订阅号（普通单次订单为空）。 */
    private String subscriptionNo;

    /** 关联自动续费计费周期序号（首月=1，次月自动续费=2+，普通单次订单为空）。 */
    private Integer cycleSeq;

    /** 下单时租户原套餐等级。 */
    private String fromPlanTier;

    /** 目标购买套餐等级。 */
    private String targetPlanTier;

    /** 计费周期：MONTHLY / YEARLY。 */
    private String billingCycle;

    /** 支付供应商编码。 */
    private String provider;

    /** 货币编码：CNY / USD。 */
    private String currency;

    /** 应付金额（最小货币单位整数）。 */
    private Long amountMinor;

    /** 应付展示金额文本（如 299.00）。 */
    private String displayAmount;

    /** 折前原价（最小货币单位整数，无优惠或历史订单等于应付金额）。 */
    private Long originalAmountMinor;

    /** 折前原价展示文本（如 299.00）。 */
    private String originalDisplayAmount;

    /** 命中的优惠码（如 AUTO_RENEW_FIRST_MONTH_88，无优惠为空）。 */
    private String discountCode;

    /** 实付金额（最小货币单位整数，未支付时为空）。 */
    private Long paidAmountMinor;

    /** 订单状态机编码。 */
    private String status;

    /** 收银交互类型：REDIRECT_URL / QR_CODE。 */
    private String checkoutType;

    /** 收银台拉起载荷（仅 PENDING 且未过期订单返回，日志脱敏排除）。 */
    @ToString.Exclude
    private String checkoutPayload;

    /** 订单支付截止时间（ISO-8601 字符串）。 */
    private String expiresAt;

    /** 渠道支付成功时间（ISO-8601 字符串，可空）。 */
    private String paidAt;

    /** 租户套餐履约完成时间（ISO-8601 字符串，可空）。 */
    private String fulfilledAt;

    /** 关单或取消时间（ISO-8601 字符串，可空）。 */
    private String closedAt;

    /** 失败或需人工介入退款原因码（可空）。 */
    private String failureCode;

    /** 系统唯一退款单号（存在退款记录时返回）。 */
    private String refundNo;

    /** 退款任务状态：PENDING / PROCESSING / SUCCEEDED / MANUAL_REQUIRED（可空）。 */
    private String refundStatus;

    /** 实际退款金额（最小货币单位整数，可空）。 */
    private Long refundAmountMinor;

    /** 实际退款展示金额文本（如 299.00，可空）。 */
    private String refundDisplayAmount;

    /** 渠道确认退款完成时间（ISO-8601 字符串，可空）。 */
    private String refundedAt;

    /** 订单创建时间（ISO-8601 字符串）。 */
    private String createTime;
}
