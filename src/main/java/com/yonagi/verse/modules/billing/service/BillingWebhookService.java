package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionWebhookData;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAck;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.domain.gateway.WebhookVerificationException;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 支付异步回调处理服务（验签拒绝不写库；TX1 入账、订阅协议事件与 TX2/TX3 幂等履约严格分离，不依赖 {@code jakarta.servlet}）。
 */
@Slf4j
@Service
public class BillingWebhookService {

    private static final String DEFAULT_JSON_CONTENT_TYPE = "application/json;charset=UTF-8";

    private final BillingGatewayRegistry gatewayRegistry;
    private final BillingOrderTxService txService;
    private final BillingFulfillmentCoordinator fulfillmentCoordinator;
    private final BillingRefundCoordinator refundCoordinator;
    private final MeterRegistry meterRegistry;
    private final BillingSubscriptionTxService subscriptionTxService;
    private final BillingSubscriptionRenewalExecutor renewalExecutor;
    private final BillingSubscriptionNoticeService noticeService;
    private final BillingRemoteUnbindExecutor remoteUnbindExecutor;
    private final TenantPlanFulfillmentPort tenantFulfillmentPort;

    @Autowired
    public BillingWebhookService(BillingGatewayRegistry gatewayRegistry,
                                 BillingOrderTxService txService,
                                 BillingFulfillmentCoordinator fulfillmentCoordinator,
                                 BillingRefundCoordinator refundCoordinator,
                                 MeterRegistry meterRegistry,
                                 BillingSubscriptionTxService subscriptionTxService,
                                 BillingSubscriptionRenewalExecutor renewalExecutor,
                                 BillingSubscriptionNoticeService noticeService,
                                 BillingRemoteUnbindExecutor remoteUnbindExecutor,
                                 TenantPlanFulfillmentPort tenantFulfillmentPort) {
        this.gatewayRegistry = gatewayRegistry;
        this.txService = txService;
        this.fulfillmentCoordinator = fulfillmentCoordinator;
        this.refundCoordinator = refundCoordinator;
        this.meterRegistry = meterRegistry;
        this.subscriptionTxService = subscriptionTxService;
        this.renewalExecutor = renewalExecutor;
        this.noticeService = noticeService;
        this.remoteUnbindExecutor = remoteUnbindExecutor;
        this.tenantFulfillmentPort = tenantFulfillmentPort;
    }

    /** 兼容既有 5 参单测构造器。 */
    public BillingWebhookService(BillingGatewayRegistry gatewayRegistry,
                                 BillingOrderTxService txService,
                                 BillingFulfillmentCoordinator fulfillmentCoordinator,
                                 BillingRefundCoordinator refundCoordinator,
                                 MeterRegistry meterRegistry) {
        this(gatewayRegistry, txService, fulfillmentCoordinator, refundCoordinator, meterRegistry,
                null, null, null, null, null);
    }

    /**
     * 处理支付商异步回调并返回符合该渠道协议的精确 HTTP 应答。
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
        } catch (RuntimeException ex) {
            // 例如 Stripe 已知事件 API Version 不匹配反序列化为空，必须返 500 告警绝不吞单。
            recordWebhookMetric(providerType.name(), "parse_error");
            log.error("billing_webhook_parse_error provider={} type={}",
                    providerType.name(), ex.getClass().getSimpleName(), ex);
            return gateway.ackFailure(500, "WEBHOOK_PARSE_ERROR");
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
                    if (tx1.unbindSubscriptionNo() != null && remoteUnbindExecutor != null) {
                        remoteUnbindExecutor.executeUnbindBySubscriptionNo(tx1.unbindSubscriptionNo());
                    }
                    // B-13：支付宝周期扣款单收到 TRADE_CLOSED 回调且本次 CAS 实际关单时，及时推进宽限期/重试槽位防止 30s 活锁。
                    if (tx1.closedTransitioned()
                            && event.action() == GatewayWebhookAction.CLOSED
                            && providerType == PaymentProviderType.ALIPAY
                            && renewalExecutor != null
                            && tx1.order() != null
                            && BillingOrderSource.AUTO_RENEW_CYCLE.name().equals(tx1.order().getOrderSource())
                            && tx1.order().getSubscriptionNo() != null) {
                        renewalExecutor.onAlipayCycleFailureConfirmed(
                                tx1.order().getSubscriptionNo(), event.eventType(), "支付宝周期扣款交易关闭");
                    }
                    recordWebhookMetric(providerType.name(), "accepted");
                    return gateway.ackSuccess();
                }
                case REFUND_REQUIRED -> {
                    if (tx1.unbindSubscriptionNo() != null && remoteUnbindExecutor != null) {
                        remoteUnbindExecutor.executeUnbindBySubscriptionNo(tx1.unbindSubscriptionNo());
                    }
                    if (tx1.refundId() != null) {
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
                    BillingFulfillmentCoordinator.SubscriptionFulfillmentContext subCtx =
                            toFulfillmentContext(event.subscriptionData());
                    fulfillmentCoordinator.fulfillPaidOrder(tx1.order(), tx1.eventId(), subCtx);
                    recordWebhookMetric(providerType.name(), "accepted");
                    return gateway.ackSuccess();
                }
                case SUBSCRIPTION_EVENT -> {
                    handleSubscriptionWebhookEvent(providerType, event, tx1.eventId());
                    recordWebhookMetric(providerType.name(), "subscription_accepted");
                    return gateway.ackSuccess();
                }
                default -> {
                    recordWebhookMetric(providerType.name(), "accepted");
                    return gateway.ackSuccess();
                }
            }
        } catch (RuntimeException ex) {
            recordWebhookMetric(providerType.name(), "error");
            log.error("billing_webhook_processing_error provider={} eventId={} orderNo={} type={}",
                    providerType.name(), event.providerEventId(), event.orderNo(),
                    ex.getClass().getSimpleName(), ex);
            return gateway.ackFailure(500, "INTERNAL_RETRYABLE_ERROR");
        }
    }

    private void handleSubscriptionWebhookEvent(PaymentProviderType providerType,
                                                GatewayWebhookEvent event,
                                                Long webhookEventId) {
        GatewaySubscriptionWebhookData subData = event.subscriptionData();
        if (subData == null) {
            txService.markWebhookEventProcessedTx(webhookEventId, null, "NO_SUB_DATA");
            return;
        }
        switch (event.action()) {
            case SUBSCRIPTION_SIGNED -> {
                if (renewalExecutor != null) {
                    renewalExecutor.handleAlipaySignedAndInitialCharge(
                            subData.subscriptionNo(),
                            subData.providerSubscriptionId(),
                            subData.providerCustomerId());
                }
            }
            case SUBSCRIPTION_RENEWAL_PAID -> {
                if (renewalExecutor != null) {
                    renewalExecutor.handleStripeRenewalPaidWebhook(event);
                }
            }
            case SUBSCRIPTION_RENEWAL_FAILED -> {
                if (renewalExecutor != null) {
                    renewalExecutor.handleStripeRenewalFailedWebhook(event);
                }
            }
            case SUBSCRIPTION_UPDATED -> {
                if (subscriptionTxService != null) {
                    BillingSubscriptionTxService.ProviderSyncResult sync =
                            subscriptionTxService.handleProviderSubscriptionSyncTx(
                                    providerType, subData.subscriptionNo(), subData.providerSubscriptionId(),
                                    false, subData.cancelAtPeriodEnd(), subData.cancelAtPeriodEndReverted());
                    applyProviderSyncSideEffects(sync);
                }
            }
            case SUBSCRIPTION_DELETED -> {
                if (subscriptionTxService != null) {
                    BillingSubscriptionTxService.ProviderSyncResult sync =
                            subscriptionTxService.handleProviderSubscriptionSyncTx(
                                    providerType, subData.subscriptionNo(), subData.providerSubscriptionId(),
                                    true, true, Boolean.FALSE);
                    applyProviderSyncSideEffects(sync);
                }
            }
            default -> {
                // ignore
            }
        }
        txService.markWebhookEventProcessedTx(webhookEventId, null, event.action().name());
    }

    private void applyProviderSyncSideEffects(BillingSubscriptionTxService.ProviderSyncResult sync) {
        if (sync == null) {
            return;
        }
        if (sync.outcome() == BillingSubscriptionTxService.ProviderSyncResult.Outcome.FORCE_IMMEDIATE_UNBIND
                && sync.subscription() != null && remoteUnbindExecutor != null) {
            remoteUnbindExecutor.executeUnbindBySubscriptionNo(sync.subscription().getSubscriptionNo());
            return;
        }
        if (sync.outcome() == BillingSubscriptionTxService.ProviderSyncResult.Outcome.UNBOUND_BY_PROVIDER
                && sync.subscription() != null) {
            if (sync.shouldClearTenantGrace() && tenantFulfillmentPort != null) {
                try {
                    tenantFulfillmentPort.updatePlanGraceUntil(sync.subscription().getTenantId(), null);
                } catch (RuntimeException ex) {
                    log.warn("billing_webhook_clear_grace_failed tenantId={}",
                            sync.subscription().getTenantId(), ex);
                }
            }
            if (noticeService != null) {
                try {
                    noticeService.dispatchSubscriptionUnboundNotice(
                            sync.subscription(), BillingSubscriptionCancelSource.PROVIDER_USER, null);
                } catch (RuntimeException ex) {
                    log.warn("billing_webhook_unbound_notice_failed subNo={}",
                            sync.subscription().getSubscriptionNo(), ex);
                }
            }
        }
    }

    private static BillingFulfillmentCoordinator.SubscriptionFulfillmentContext toFulfillmentContext(
            GatewaySubscriptionWebhookData subData) {
        if (subData == null) {
            return BillingFulfillmentCoordinator.SubscriptionFulfillmentContext.EMPTY;
        }
        return new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(
                subData.providerSubscriptionId(),
                subData.providerCustomerId(),
                subData.periodStart(),
                subData.periodEnd());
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
