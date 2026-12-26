package com.yonagi.verse.modules.billing.web.openapi.dto;

import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;
import lombok.Data;

/**
 * OpenAPI 团队支付订单只读对账响应 DTO（物理裁剪 {@code checkoutPayload} 与 {@code checkoutType}，
 * 全部时间字段归一化为上海时区秒级 ISO-8601）。
 */
@Data
public class OpenApiBillingOrderRespDTO {

    /** 商户业务唯一订单号。 */
    private String orderNo;

    /** 所属团队租户 ID（字符串）。 */
    private String tenantId;

    /** 订单类型：UPGRADE / RENEW。 */
    private String orderType;

    /** 订单来源：MANUAL / AUTO_RENEW_INITIAL / AUTO_RENEW_CYCLE。 */
    private String orderSource;

    /** 关联自动续费订阅号（普通单次订单为空）。 */
    private String subscriptionNo;

    /** 关联自动续费计费周期序号（普通单次订单为空）。 */
    private Integer cycleSeq;

    /** 下单时原套餐等级。 */
    private String fromPlanTier;

    /** 目标购买套餐等级。 */
    private String targetPlanTier;

    /** 计费周期：MONTHLY / YEARLY。 */
    private String billingCycle;

    /** 支付供应商编码：ALIPAY / STRIPE。 */
    private String provider;

    /** 货币编码：CNY / USD。 */
    private String currency;

    /** 应付金额（最小货币单位整数）。 */
    private Long amountMinor;

    /** 应付展示金额文本。 */
    private String displayAmount;

    /** 折前原价（最小货币单位整数）。 */
    private Long originalAmountMinor;

    /** 折前原价展示文本。 */
    private String originalDisplayAmount;

    /** 命中的优惠码（无优惠为空）。 */
    private String discountCode;

    /** 实付金额（最小货币单位整数，未支付为空）。 */
    private Long paidAmountMinor;

    /** 订单状态编码。 */
    private String status;

    /** 订单支付截止时间（上海时区秒级 ISO-8601）。 */
    private String expiresAt;

    /** 支付成功时间（上海时区秒级 ISO-8601，可空）。 */
    private String paidAt;

    /** 履约完成时间（上海时区秒级 ISO-8601，可空）。 */
    private String fulfilledAt;

    /** 关单或取消时间（上海时区秒级 ISO-8601，可空）。 */
    private String closedAt;

    /** 失败或退款原因码（可空）。 */
    private String failureCode;

    /** 退款单号（存在退款时返回）。 */
    private String refundNo;

    /** 退款任务状态（可空）。 */
    private String refundStatus;

    /** 实际退款金额（最小货币单位整数，可空）。 */
    private Long refundAmountMinor;

    /** 实际退款展示金额文本（可空）。 */
    private String refundDisplayAmount;

    /** 退款完成时间（上海时区秒级 ISO-8601，可空）。 */
    private String refundedAt;

    /** 订单创建时间（上海时区秒级 ISO-8601）。 */
    private String createdAt;

    /** 从内部订单详情显式映射，裁剪收银台载荷并归一化时间字段。 */
    public static OpenApiBillingOrderRespDTO from(BillingOrderDetailRespDTO src) {
        if (src == null) {
            return null;
        }
        OpenApiBillingOrderRespDTO dto = new OpenApiBillingOrderRespDTO();
        dto.setOrderNo(src.getOrderNo());
        dto.setTenantId(src.getTenantId());
        dto.setOrderType(src.getOrderType());
        dto.setOrderSource(src.getOrderSource());
        dto.setSubscriptionNo(src.getSubscriptionNo());
        dto.setCycleSeq(src.getCycleSeq());
        dto.setFromPlanTier(src.getFromPlanTier());
        dto.setTargetPlanTier(src.getTargetPlanTier());
        dto.setBillingCycle(src.getBillingCycle());
        dto.setProvider(src.getProvider());
        dto.setCurrency(src.getCurrency());
        dto.setAmountMinor(src.getAmountMinor());
        dto.setDisplayAmount(src.getDisplayAmount());
        dto.setOriginalAmountMinor(src.getOriginalAmountMinor());
        dto.setOriginalDisplayAmount(src.getOriginalDisplayAmount());
        dto.setDiscountCode(src.getDiscountCode());
        dto.setPaidAmountMinor(src.getPaidAmountMinor());
        dto.setStatus(src.getStatus());
        dto.setExpiresAt(OpenApiTimestamps.normalizeIso(src.getExpiresAt()));
        dto.setPaidAt(OpenApiTimestamps.normalizeIso(src.getPaidAt()));
        dto.setFulfilledAt(OpenApiTimestamps.normalizeIso(src.getFulfilledAt()));
        dto.setClosedAt(OpenApiTimestamps.normalizeIso(src.getClosedAt()));
        dto.setFailureCode(src.getFailureCode());
        dto.setRefundNo(src.getRefundNo());
        dto.setRefundStatus(src.getRefundStatus());
        dto.setRefundAmountMinor(src.getRefundAmountMinor());
        dto.setRefundDisplayAmount(src.getRefundDisplayAmount());
        dto.setRefundedAt(OpenApiTimestamps.normalizeIso(src.getRefundedAt()));
        dto.setCreatedAt(OpenApiTimestamps.normalizeIso(src.getCreateTime()));
        return dto;
    }
}
