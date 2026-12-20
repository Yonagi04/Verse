package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.BillingMoneyConverter;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;

import java.time.LocalDateTime;

/**
 * 支付订单实体至 HTTP 响应 DTO 的显式映射器（不使用反射 BeanUtils）。
 */
public final class BillingOrderViewMapper {

    private BillingOrderViewMapper() {
    }

    /** 将订单实体转换为详情 DTO（不含退款摘要）。 */
    public static BillingOrderDetailRespDTO toDetail(BillingOrderDO order,
                                                     boolean includeCheckoutPayload,
                                                     LocalDateTime now) {
        return toDetail(order, null, includeCheckoutPayload, now);
    }

    /** 将订单实体及最新关联退款单转换为详情 DTO（仅在允许展示收银台且订单为未过期 PENDING 时返回 checkoutPayload）。 */
    public static BillingOrderDetailRespDTO toDetail(BillingOrderDO order,
                                                     BillingRefundDO refund,
                                                     boolean includeCheckoutPayload,
                                                     LocalDateTime now) {
        BillingOrderDetailRespDTO dto = new BillingOrderDetailRespDTO();
        dto.setOrderNo(order.getOrderNo());
        dto.setTenantId(String.valueOf(order.getTenantId()));
        dto.setOrderType(order.getOrderType());
        dto.setOrderSource(order.getOrderSource() == null ? "MANUAL" : order.getOrderSource());
        dto.setSubscriptionNo(order.getSubscriptionNo());
        dto.setCycleSeq(order.getCycleSeq());
        dto.setFromPlanTier(order.getFromPlanTier());
        dto.setTargetPlanTier(order.getTargetPlanTier());
        dto.setBillingCycle(order.getBillingCycle());
        dto.setProvider(order.getProvider());
        dto.setCurrency(order.getCurrency());
        dto.setAmountMinor(order.getAmountMinor());
        dto.setDisplayAmount(order.getAmountMinor() == null || order.getAmountMinor() <= 0L
                ? "0.00" : BillingMoneyConverter.minorToMajorString(order.getAmountMinor()));
        Long effectiveOriginal = order.getOriginalAmountMinor() != null
                ? order.getOriginalAmountMinor() : order.getAmountMinor();
        dto.setOriginalAmountMinor(effectiveOriginal);
        dto.setOriginalDisplayAmount(effectiveOriginal == null || effectiveOriginal <= 0L
                ? "0.00" : BillingMoneyConverter.minorToMajorString(effectiveOriginal));
        dto.setDiscountCode(order.getDiscountCode());
        dto.setPaidAmountMinor(order.getPaidAmountMinor());
        dto.setStatus(order.getStatus());
        dto.setCheckoutType(order.getCheckoutType());
        boolean canExposePayload = includeCheckoutPayload
                && BillingOrderStatus.PENDING.name().equals(order.getStatus())
                && (order.getExpiresAt() == null || now == null || order.getExpiresAt().isAfter(now));
        dto.setCheckoutPayload(canExposePayload ? order.getCheckoutPayload() : null);
        dto.setExpiresAt(formatTime(order.getExpiresAt()));
        dto.setPaidAt(formatTime(order.getPaidAt()));
        dto.setFulfilledAt(formatTime(order.getFulfilledAt()));
        dto.setClosedAt(formatTime(order.getClosedAt()));
        dto.setFailureCode(order.getFailureCode());
        if (refund != null) {
            dto.setRefundNo(refund.getRefundNo());
            dto.setRefundStatus(refund.getStatus());
            dto.setRefundAmountMinor(refund.getRefundAmountMinor());
            dto.setRefundDisplayAmount(refund.getRefundAmountMinor() == null || refund.getRefundAmountMinor() <= 0L
                    ? null : BillingMoneyConverter.minorToMajorString(refund.getRefundAmountMinor()));
            dto.setRefundedAt(formatTime(refund.getRefundedAt()));
        }
        dto.setCreateTime(formatTime(order.getCreateTime()));
        return dto;
    }

    private static String formatTime(LocalDateTime time) {
        return time == null ? null : time.toString();
    }
}
