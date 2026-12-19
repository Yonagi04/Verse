package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAck;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.domain.gateway.WebhookVerificationException;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 支付异步回调处理服务（验签拒绝不写库；TX1 入账与 TX2/TX3 幂等履约严格分离，不依赖 {@code jakarta.servlet}）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingWebhookService {

    private static final String DEFAULT_JSON_CONTENT_TYPE = "application/json;charset=UTF-8";

    private final BillingGatewayRegistry gatewayRegistry;
    private final BillingOrderTxService txService;
    private final BillingFulfillmentCoordinator fulfillmentCoordinator;
    private final BillingRefundCoordinator refundCoordinator;
    private final MeterRegistry meterRegistry;

    /**
     * 处理支付商异步回调并返回符合该渠道协议的精确 HTTP 应答。
     *
     * @param request 经控制器有界流截断读取后的原始报文值对象
     * @return 渠道协议应答（含精确 HTTP 状态码与正文）
     */
    public GatewayWebhookAck handleWebhook(GatewayWebhookRequest request) {
        PaymentProviderType providerType = PaymentProviderType.fromCode(request.providerPathKey());
        if (providerType == null) {
            recordWebhookMetric("UNKNOWN", "unknown_provider");
            return new GatewayWebhookAck(400, DEFAULT_JSON_CONTENT_TYPE, "{\"reason\":\"UNKNOWN_PROVIDER\"}");
        }
        PaymentGateway gateway = gatewayRegistry.findSettlementGateway(providerType);
        if (gateway == null) {
            recordWebhookMetric(providerType.name(), "provider_not_configured");
            return new GatewayWebhookAck(400, DEFAULT_JSON_CONTENT_TYPE, "{\"reason\":\"PROVIDER_NOT_CONFIGURED\"}");
        }

        GatewayWebhookEvent event;
        try {
            event = gateway.parseAndVerifyWebhook(request);
        } catch (WebhookVerificationException ex) {
            recordWebhookMetric(providerType.name(), "invalid_signature");
            log.warn("billing_webhook_rejected provider={} status={} reason={}",
                    providerType.name(), ex.httpStatus(), ex.reasonCode());
            return gateway.ackFailure(ex.httpStatus(), ex.reasonCode());
        }

        String digest = sha256Hex(request.rawBody());
        try {
            BillingOrderTxService.WebhookTxResult tx1 = txService.recordWebhookAndApplyTx(providerType, event, digest);
            switch (tx1.outcome()) {
                case DUPLICATE_DONE -> {
                    recordWebhookMetric(providerType.name(), "duplicate");
                    return gateway.ackSuccess();
                }
                case IGNORED, COMPLETED_NO_FULFILL -> {
                    recordWebhookMetric(providerType.name(), "accepted");
                    return gateway.ackSuccess();
                }
                case REFUND_REQUIRED -> {
                    if (tx1.refundId() != null) {
                        // TX1 已落库退款任务，事务外非阻塞尝试即时退款；内部已消化异常，Webhook 始终返 200。
                        refundCoordinator.executeRefundIfEnabled(tx1.refundId());
                    }
                    recordWebhookMetric(providerType.name(), "refund_required");
                    return gateway.ackSuccess();
                }
                case NEEDS_CAPTURE -> {
                    handleCaptureAndFulfill(gateway, providerType, tx1.order(), tx1.eventId());
                    recordWebhookMetric(providerType.name(), "accepted");
                    return gateway.ackSuccess();
                }
                case READY_FOR_FULFILLMENT -> {
                    fulfillmentCoordinator.fulfillPaidOrder(tx1.order(), tx1.eventId());
                    recordWebhookMetric(providerType.name(), "accepted");
                    return gateway.ackSuccess();
                }
                default -> {
                    recordWebhookMetric(providerType.name(), "accepted");
                    return gateway.ackSuccess();
                }
            }
        } catch (RuntimeException ex) {
            // 瞬时故障（如 DB 抖动或 QueryWriteInterceptor Redis 栅栏异常）返 HTTP 500 触发上游退避重试。
            recordWebhookMetric(providerType.name(), "error");
            log.error("billing_webhook_processing_error provider={} eventId={} orderNo={} type={}",
                    providerType.name(), event.providerEventId(), event.orderNo(),
                    ex.getClass().getSimpleName(), ex);
            return gateway.ackFailure(500, "INTERNAL_RETRYABLE_ERROR");
        }
    }

    private void handleCaptureAndFulfill(PaymentGateway gateway,
                                         PaymentProviderType providerType,
                                         BillingOrderDO activeOrder,
                                         Long webhookEventId) {
        GatewayOrderQueryResult captured = gateway.captureOrder(
                activeOrder.getOrderNo(), activeOrder.getProviderSessionId(), "capture-" + activeOrder.getOrderNo());
        if (captured.state() == GatewayPaymentState.PAID) {
            BillingOrderTxService.PaymentApplyResult applied =
                    txService.applySyncPaidTx(activeOrder.getOrderNo(), providerType, captured);
            if (applied.outcome() == BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT) {
                fulfillmentCoordinator.fulfillPaidOrder(applied.order(), webhookEventId);
            } else if (applied.outcome() == BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED
                    && applied.refundId() != null) {
                refundCoordinator.executeRefundIfEnabled(applied.refundId());
            }
        }
    }

    private void recordWebhookMetric(String provider, String outcome) {
        meterRegistry.counter("verse.billing.webhook.total",
                "provider", provider,
                "outcome", outcome).increment();
    }

    private static String sha256Hex(byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(body == null ? new byte[0] : body));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
