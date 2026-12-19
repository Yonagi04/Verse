package com.yonagi.verse.modules.billing.domain.gateway;

import java.time.LocalDateTime;

/**
 * 上游支付渠道退款执行或退款查单归一化结果。
 *
 * @param state            归一化退款状态
 * @param providerRefundNo 渠道返回的退款流水号（可空）
 * @param refundedAt       渠道确认退款完成时间（上海时间，可空）
 * @param failureCode      终态拒绝原因码（可空）
 * @param failureMessage   脱敏失败摘要（可空）
 */
public record GatewayRefundResult(
        GatewayRefundState state,
        String providerRefundNo,
        LocalDateTime refundedAt,
        String failureCode,
        String failureMessage) {

    /** 构造退款成功结果。 */
    public static GatewayRefundResult succeeded(String providerRefundNo, LocalDateTime refundedAt) {
        return new GatewayRefundResult(GatewayRefundState.SUCCEEDED, providerRefundNo, refundedAt, null, null);
    }

    /** 构造退款处理中结果。 */
    public static GatewayRefundResult processing(String providerRefundNo, String summary) {
        return new GatewayRefundResult(GatewayRefundState.PROCESSING, providerRefundNo, null, null, summary);
    }

    /** 构造渠道未找到退款记录结果。 */
    public static GatewayRefundResult notFound() {
        return new GatewayRefundResult(GatewayRefundState.NOT_FOUND, null, null, null, null);
    }

    /** 构造渠道确定性不可重试失败结果。 */
    public static GatewayRefundResult failedTerminal(String failureCode, String failureMessage) {
        return new GatewayRefundResult(GatewayRefundState.FAILED_TERMINAL, null, null, failureCode, failureMessage);
    }
}
