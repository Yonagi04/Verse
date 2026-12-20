package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCloseOutcome;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 支付订单主动同步查单、主动取消、关闭后迟到付款探查与后台滞留补偿编排服务。
 */
@Slf4j
@Service
public class BillingSyncService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Duration SYNC_DEBOUNCE = Duration.ofSeconds(5);
    private static final long CLOSED_MANUAL_SYNC_WINDOW_HOURS = 24L;
    private static final long FIRST_POST_CLOSE_PROBE_SECONDS = 60L;
    private static final String TENANT_TYPE_PERSONAL = "PERSONAL";

    private final BillingOrderMapper orderMapper;
    private final BillingRefundMapper refundMapper;
    private final BillingOrderTxService txService;
    private final BillingFulfillmentCoordinator fulfillmentCoordinator;
    private final BillingRefundCoordinator refundCoordinator;
    private final BillingGatewayRegistry gatewayRegistry;
    private final BillingProperties properties;
    private final TenantAccessPort tenantAccess;
    private final StringRedisTemplate stringRedisTemplate;
    private final MeterRegistry meterRegistry;
    private final BillingSubscriptionTxService subscriptionTxService;
    private final BillingSubscriptionRenewalExecutor renewalExecutor;
    private final BillingRemoteUnbindExecutor remoteUnbindExecutor;
    private final Clock clock = Clock.system(SHANGHAI);

    @Autowired
    public BillingSyncService(BillingOrderMapper orderMapper,
                              BillingRefundMapper refundMapper,
                              BillingOrderTxService txService,
                              BillingFulfillmentCoordinator fulfillmentCoordinator,
                              BillingRefundCoordinator refundCoordinator,
                              BillingGatewayRegistry gatewayRegistry,
                              BillingProperties properties,
                              TenantAccessPort tenantAccess,
                              StringRedisTemplate stringRedisTemplate,
                              MeterRegistry meterRegistry,
                              BillingSubscriptionTxService subscriptionTxService,
                              BillingSubscriptionRenewalExecutor renewalExecutor,
                              BillingRemoteUnbindExecutor remoteUnbindExecutor) {
        this.orderMapper = orderMapper;
        this.refundMapper = refundMapper;
        this.txService = txService;
        this.fulfillmentCoordinator = fulfillmentCoordinator;
        this.refundCoordinator = refundCoordinator;
        this.gatewayRegistry = gatewayRegistry;
        this.properties = properties;
        this.tenantAccess = tenantAccess;
        this.stringRedisTemplate = stringRedisTemplate;
        this.meterRegistry = meterRegistry;
        this.subscriptionTxService = subscriptionTxService;
        this.renewalExecutor = renewalExecutor;
        this.remoteUnbindExecutor = remoteUnbindExecutor;
    }

    /** 兼容既有 10 参单测构造器。 */
    public BillingSyncService(BillingOrderMapper orderMapper,
                              BillingRefundMapper refundMapper,
                              BillingOrderTxService txService,
                              BillingFulfillmentCoordinator fulfillmentCoordinator,
                              BillingRefundCoordinator refundCoordinator,
                              BillingGatewayRegistry gatewayRegistry,
                              BillingProperties properties,
                              TenantAccessPort tenantAccess,
                              StringRedisTemplate stringRedisTemplate,
                              MeterRegistry meterRegistry) {
        this(orderMapper, refundMapper, txService, fulfillmentCoordinator, refundCoordinator, gatewayRegistry,
                properties, tenantAccess, stringRedisTemplate, meterRegistry, null, null, null);
    }

    /** 管理员显式触发单笔订单主动查单同步（5 秒防抖）。 */
    public BillingOrderDetailRespDTO syncOrder(UserContext actor, String orderNo) {
        BillingOrderDO order = requireOwnedOrder(actor, orderNo);
        BillingOrderStatus status = BillingOrderStatus.fromCode(order.getStatus());
        if (status == BillingOrderStatus.FULFILLED || status == BillingOrderStatus.REFUNDED) {
            return toDetailWithRefund(order, false);
        }

        enforceSyncDebounce(order.getOrderNo());

        if (status == BillingOrderStatus.PAID) {
            BillingOrderDO fulfilled = fulfillmentCoordinator.fulfillPaidOrder(order, null);
            return toDetailWithRefund(fulfilled, false);
        }

        if (status == BillingOrderStatus.REFUNDING || status == BillingOrderStatus.REFUND_REQUIRED) {
            BillingRefundDO refund = refundMapper.selectLatestByOrderNo(order.getOrderNo());
            if (refund != null) {
                refundCoordinator.syncOrExecuteRefund(refund.getId());
            }
            BillingOrderDO refreshed = orderMapper.selectByOrderNo(order.getOrderNo());
            return toDetailWithRefund(refreshed == null ? order : refreshed, false);
        }

        if (status != null && status.isClosedWithoutPayment()) {
            if (!isWithinClosedManualSyncWindow(order, LocalDateTime.now(clock))) {
                return toDetailWithRefund(order, false);
            }
            BillingOrderDO probed = probeClosedOrderForLatePayment(order, false);
            return toDetailWithRefund(probed, false);
        }

        BillingOrderDO synced = queryAndReconcileOrder(order, false);
        return toDetailWithRefund(synced, true);
    }

    /** 管理员主动取消仍处于 {@code PENDING} 的订单。 */
    public BillingOrderDetailRespDTO cancelOrder(UserContext actor, String orderNo) {
        BillingOrderDO order = requireOwnedOrder(actor, orderNo);
        BillingOrderStatus status = BillingOrderStatus.fromCode(order.getStatus());
        if (status == BillingOrderStatus.CANCELED) {
            return toDetailWithRefund(order, false);
        }
        if (status != BillingOrderStatus.PENDING) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_STATE_INVALID);
        }

        PaymentProviderType providerType = PaymentProviderType.fromCode(order.getProvider());
        PaymentGateway gateway = gatewayRegistry.findSettlementGateway(providerType);
        if (gateway == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_PROVIDER_UNAVAILABLE);
        }

        GatewayOrderQueryResult firstCheck = gateway.queryOrder(
                order.getOrderNo(), order.getProviderSessionId(), order.getProviderTradeNo());
        if (firstCheck.state() == GatewayPaymentState.PAID) {
            BillingOrderDO settled = settlePaidFromQuery(order.getOrderNo(), providerType, firstCheck);
            return toDetailWithRefund(settled, false);
        }

        GatewayCloseOutcome closeOutcome = GatewayCloseOutcome.CLOSED_CONFIRMED;
        GatewayOrderQueryResult secondCheck = null;
        if (gateway.supportsRemoteClose()) {
            closeOutcome = gateway.closeOrder(order.getOrderNo(), order.getProviderSessionId());
            if (closeOutcome == GatewayCloseOutcome.FAILED) {
                secondCheck = gateway.queryOrder(
                        order.getOrderNo(), order.getProviderSessionId(), order.getProviderTradeNo());
                if (secondCheck.state() == GatewayPaymentState.PAID) {
                    BillingOrderDO settled = settlePaidFromQuery(order.getOrderNo(), providerType, secondCheck);
                    return toDetailWithRefund(settled, false);
                }
                if (secondCheck.state() != GatewayPaymentState.CLOSED
                        && secondCheck.state() != GatewayPaymentState.NOT_FOUND) {
                    throw new ServerException(BillingErrorCodeEnum.BILLING_SYNC_FAILED);
                }
            }
        }

        boolean remoteNotCreated = closeOutcome == GatewayCloseOutcome.NOT_FOUND_ON_PROVIDER
                || firstCheck.state() == GatewayPaymentState.NOT_FOUND
                || (secondCheck != null && secondCheck.state() == GatewayPaymentState.NOT_FOUND);
        LocalDateTime postCloseProbeAt = computeInitialPostCloseProbeAt(gateway, order, remoteNotCreated, false);

        BillingOrderTxService.MarkClosedResult closedResult = txService.markClosedWithResultTx(
                order.getOrderNo(), BillingOrderStatus.PENDING, order.getVersion(),
                BillingOrderStatus.CANCELED, "USER_CANCELED", postCloseProbeAt);
        BillingOrderDO afterClose = closedResult == null ? null : closedResult.order();
        if (afterClose != null && BillingOrderStatus.PAID.name().equals(afterClose.getStatus())) {
            afterClose = fulfillmentCoordinator.fulfillPaidOrder(afterClose, null);
        } else if (closedResult != null && closedResult.transitioned()) {
            // B-09：仅当本次关单 CAS 实际生效时关闭关联 PENDING_SIGN 订阅，防止并发已 PAID/FULFILLED 时误杀合法订阅。
            notifyInitialOrderClosedIfNeeded(order, BillingSubscriptionCancelSource.PLATFORM_ADMIN);
        }
        return toDetailWithRefund(afterClose == null ? order : afterClose, false);
    }

    /** 供后台补偿任务调用：处理滞留 PAID、未知 INIT 或已过期的 PENDING 订单。 */
    public void compensateOrder(BillingOrderDO order) {
        if (order == null) {
            return;
        }
        BillingOrderStatus status = BillingOrderStatus.fromCode(order.getStatus());
        if (status == null || status.isTerminal()) {
            return;
        }

        if (status == BillingOrderStatus.PAID) {
            fulfillmentCoordinator.fulfillPaidOrder(order, null);
            return;
        }

        if (status == BillingOrderStatus.INIT) {
            queryAndReconcileOrder(order, true);
            return;
        }

        if (status == BillingOrderStatus.PENDING) {
            LocalDateTime now = LocalDateTime.now(clock);
            if (order.getExpiresAt() == null || order.getExpiresAt().isAfter(now)) {
                return;
            }
            expirePendingOrder(order);
        }
    }

    /** 专用关闭后迟到付款探查方法。 */
    public BillingOrderDO probeClosedOrderForLatePayment(BillingOrderDO order, boolean fromJob) {
        if (order == null) {
            return null;
        }
        BillingOrderStatus currentStatus = BillingOrderStatus.fromCode(order.getStatus());
        if (currentStatus == null || !currentStatus.isClosedWithoutPayment()) {
            return order;
        }
        PaymentProviderType providerType = PaymentProviderType.fromCode(order.getProvider());
        PaymentGateway gateway = gatewayRegistry.findSettlementGateway(providerType);
        if (gateway == null) {
            if (fromJob) {
                throw new ServerException(BillingErrorCodeEnum.BILLING_PROVIDER_UNAVAILABLE);
            }
            return order;
        }

        GatewayOrderQueryResult query = gateway.queryOrder(
                order.getOrderNo(), order.getProviderSessionId(), order.getProviderTradeNo());
        if (query.state() == GatewayPaymentState.PAID) {
            recordPostCloseProbeMetric(providerType, "late_paid_detected");
            return settlePaidFromQuery(order.getOrderNo(), providerType, query);
        }
        if (query.state() == GatewayPaymentState.CLOSED) {
            if (fromJob) {
                txService.clearPostCloseProbeTx(order.getOrderNo(), currentStatus, order.getVersion());
            }
            recordPostCloseProbeMetric(providerType, "closed_confirmed");
            return order;
        }
        if (fromJob) {
            txService.advancePostCloseProbeTx(order, false);
            recordPostCloseProbeMetric(providerType, "expired_done");
        }
        return order;
    }

    private BillingOrderDO queryAndReconcileOrder(BillingOrderDO order, boolean markNotFoundFailed) {
        PaymentProviderType providerType = PaymentProviderType.fromCode(order.getProvider());
        PaymentGateway gateway = gatewayRegistry.findSettlementGateway(providerType);
        if (gateway == null) {
            throw new ServerException(BillingErrorCodeEnum.BILLING_PROVIDER_UNAVAILABLE);
        }
        BillingOrderStatus currentStatus = BillingOrderStatus.fromCode(order.getStatus());
        GatewayOrderQueryResult query = gateway.queryOrder(
                order.getOrderNo(), order.getProviderSessionId(), order.getProviderTradeNo());

        if (query.state() == GatewayPaymentState.APPROVED_READY_TO_CAPTURE) {
            LocalDateTime now = LocalDateTime.now(clock);
            if (currentStatus != null && currentStatus.isActive()
                    && order.getExpiresAt() != null && order.getExpiresAt().isAfter(now)) {
                query = gateway.captureOrder(
                        order.getOrderNo(), order.getProviderSessionId(), "capture-" + order.getOrderNo());
            } else {
                return order;
            }
        }

        if (query.state() == GatewayPaymentState.PAID) {
            return settlePaidFromQuery(order.getOrderNo(), providerType, query);
        }
        if (query.state() == GatewayPaymentState.CLOSED) {
            BillingOrderTxService.MarkClosedResult closed = txService.markClosedWithResultTx(
                    order.getOrderNo(), currentStatus, order.getVersion(),
                    BillingOrderStatus.FAILED, "PROVIDER_CLOSED", null);
            if (closed != null && closed.transitioned()) {
                notifyOrderConfirmedFailed(order, providerType, "PROVIDER_CLOSED");
            }
            return closed == null ? null : closed.order();
        }
        if (query.state() == GatewayPaymentState.NOT_FOUND && markNotFoundFailed
                && currentStatus == BillingOrderStatus.INIT) {
            BillingOrderTxService.MarkClosedResult closed = txService.markClosedWithResultTx(
                    order.getOrderNo(), BillingOrderStatus.INIT, order.getVersion(),
                    BillingOrderStatus.FAILED, "INIT_NOT_FOUND_ON_PROVIDER", null);
            if (closed != null && closed.transitioned()) {
                notifyOrderConfirmedFailed(order, providerType, "INIT_NOT_FOUND_ON_PROVIDER");
            }
            return closed == null ? null : closed.order();
        }
        return orderMapper.selectByOrderNo(order.getOrderNo());
    }

    private void expirePendingOrder(BillingOrderDO order) {
        PaymentProviderType providerType = PaymentProviderType.fromCode(order.getProvider());
        PaymentGateway gateway = gatewayRegistry.findSettlementGateway(providerType);
        if (gateway == null) {
            throw new ServerException(BillingErrorCodeEnum.BILLING_PROVIDER_UNAVAILABLE);
        }
        GatewayOrderQueryResult query = gateway.queryOrder(
                order.getOrderNo(), order.getProviderSessionId(), order.getProviderTradeNo());
        if (query.state() == GatewayPaymentState.PAID) {
            settlePaidFromQuery(order.getOrderNo(), providerType, query);
            return;
        }
        GatewayCloseOutcome closeOutcome = GatewayCloseOutcome.CLOSED_CONFIRMED;
        GatewayOrderQueryResult recheck = null;
        if (gateway.supportsRemoteClose()
                && query.state() != GatewayPaymentState.CLOSED
                && query.state() != GatewayPaymentState.NOT_FOUND) {
            closeOutcome = gateway.closeOrder(order.getOrderNo(), order.getProviderSessionId());
            if (closeOutcome == GatewayCloseOutcome.FAILED) {
                recheck = gateway.queryOrder(
                        order.getOrderNo(), order.getProviderSessionId(), order.getProviderTradeNo());
                if (recheck.state() == GatewayPaymentState.PAID) {
                    settlePaidFromQuery(order.getOrderNo(), providerType, recheck);
                    return;
                }
                if (recheck.state() != GatewayPaymentState.CLOSED
                        && recheck.state() != GatewayPaymentState.NOT_FOUND) {
                    throw new ServerException(BillingErrorCodeEnum.BILLING_SYNC_FAILED);
                }
            }
        }
        boolean remoteNotCreated = query.state() == GatewayPaymentState.NOT_FOUND
                || closeOutcome == GatewayCloseOutcome.NOT_FOUND_ON_PROVIDER
                || (recheck != null && recheck.state() == GatewayPaymentState.NOT_FOUND);
        LocalDateTime postCloseProbeAt = computeInitialPostCloseProbeAt(gateway, order, remoteNotCreated, true);
        BillingOrderTxService.MarkClosedResult closed = txService.markClosedWithResultTx(
                order.getOrderNo(), BillingOrderStatus.PENDING, order.getVersion(),
                BillingOrderStatus.EXPIRED, "ORDER_EXPIRED", postCloseProbeAt);
        if (closed != null && closed.transitioned()) {
            notifyInitialOrderClosedIfNeeded(order, BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED);
        }
    }

    private void notifyOrderConfirmedFailed(BillingOrderDO order,
                                            PaymentProviderType providerType,
                                            String failureCode) {
        if (BillingOrderSource.AUTO_RENEW_INITIAL.name().equals(order.getOrderSource())) {
            notifyInitialOrderClosedIfNeeded(order, BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED);
            return;
        }
        if (BillingOrderSource.AUTO_RENEW_CYCLE.name().equals(order.getOrderSource())
                && providerType == PaymentProviderType.ALIPAY
                && renewalExecutor != null
                && order.getSubscriptionNo() != null) {
            renewalExecutor.onAlipayCycleFailureConfirmed(
                    order.getSubscriptionNo(), failureCode, "支付宝周期扣款确认失败");
        }
    }

    private void notifyInitialOrderClosedIfNeeded(BillingOrderDO order,
                                                  BillingSubscriptionCancelSource cancelSource) {
        if (subscriptionTxService == null || order == null
                || !BillingOrderSource.AUTO_RENEW_INITIAL.name().equals(order.getOrderSource())
                || order.getSubscriptionNo() == null) {
            return;
        }
        List<String> unbind = subscriptionTxService.markSignFailedIfPendingTx(
                order.getSubscriptionNo(), cancelSource);
        if (remoteUnbindExecutor != null && !unbind.isEmpty()) {
            remoteUnbindExecutor.executeUnbindAll(unbind);
        }
    }

    private LocalDateTime computeInitialPostCloseProbeAt(PaymentGateway gateway,
                                                         BillingOrderDO order,
                                                         boolean remoteNotCreated,
                                                         boolean isExpiryClose) {
        if (!properties.getPostCloseProbe().isEnabled()
                || gateway.guaranteesPreAuthRemoteClose()
                || !remoteNotCreated) {
            return null;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        int graceMinutes = Math.max(1, properties.getPostCloseProbe().getGraceAfterExpireMinutes());
        LocalDateTime expiresAt = order.getExpiresAt() == null ? now : order.getExpiresAt();
        LocalDateTime finalProbeAt = expiresAt.plusMinutes(graceMinutes);
        if (!now.isBefore(finalProbeAt)) {
            return null;
        }
        if (isExpiryClose) {
            return finalProbeAt;
        }
        LocalDateTime firstProbe = now.plusSeconds(FIRST_POST_CLOSE_PROBE_SECONDS);
        return firstProbe.isAfter(finalProbeAt) ? finalProbeAt : firstProbe;
    }

    private BillingOrderDO settlePaidFromQuery(String orderNo,
                                               PaymentProviderType providerType,
                                               GatewayOrderQueryResult query) {
        BillingOrderTxService.PaymentApplyResult applied = txService.applySyncPaidTx(orderNo, providerType, query);
        if (applied.outcome() == BillingOrderTxService.PaymentApplyOutcome.READY_FOR_FULFILLMENT) {
            BillingFulfillmentCoordinator.SubscriptionFulfillmentContext subCtx =
                    new BillingFulfillmentCoordinator.SubscriptionFulfillmentContext(
                            query.providerSubscriptionId(),
                            query.providerCustomerId(),
                            query.periodStart(),
                            query.periodEnd());
            return fulfillmentCoordinator.fulfillPaidOrder(applied.order(), null, subCtx);
        }
        if (applied.unbindSubscriptionNo() != null && remoteUnbindExecutor != null) {
            remoteUnbindExecutor.executeUnbindBySubscriptionNo(applied.unbindSubscriptionNo());
        }
        if (applied.outcome() == BillingOrderTxService.PaymentApplyOutcome.REFUND_ENQUEUED
                && applied.refundId() != null) {
            refundCoordinator.executeRefundIfEnabled(applied.refundId());
            BillingOrderDO refreshed = orderMapper.selectByOrderNo(orderNo);
            return refreshed == null ? applied.order() : refreshed;
        }
        return applied.order();
    }

    private BillingOrderDetailRespDTO toDetailWithRefund(BillingOrderDO order, boolean includeCheckoutPayload) {
        BillingRefundDO latestRefund = refundMapper.selectLatestByOrderNo(order.getOrderNo());
        return BillingOrderViewMapper.toDetail(order, latestRefund, includeCheckoutPayload, LocalDateTime.now(clock));
    }

    private boolean isWithinClosedManualSyncWindow(BillingOrderDO order, LocalDateTime now) {
        LocalDateTime anchor = order.getCreateTime() != null ? order.getCreateTime() : order.getExpiresAt();
        if (anchor == null) {
            return true;
        }
        return !now.isAfter(anchor.plusHours(CLOSED_MANUAL_SYNC_WINDOW_HOURS));
    }

    private BillingOrderDO requireOwnedOrder(UserContext actor, String orderNo) {
        if (actor == null || actor.getUserId() == null || actor.getCurrentTenantId() == null
                || orderNo == null || orderNo.isBlank()) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND);
        }
        Long tenantId = actor.getCurrentTenantId();
        TenantAccessPort.TenantSnapshot tenant = tenantAccess.requireContext(actor, tenantId);
        tenantAccess.requireAdmin(actor.getUserId(), tenantId);
        if (TENANT_TYPE_PERSONAL.equals(tenant.type())) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND);
        }
        BillingOrderDO order = orderMapper.selectByOrderNoAndTenant(orderNo.trim(), tenantId);
        if (order == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND);
        }
        return order;
    }

    private void enforceSyncDebounce(String orderNo) {
        String key = RedisKeyConstant.BILLING_SYNC_RATE_LIMIT_KEY + orderNo;
        try {
            Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, "1", SYNC_DEBOUNCE);
            if (Boolean.FALSE.equals(acquired)) {
                throw new ClientException(BillingErrorCodeEnum.BILLING_RATE_LIMITED);
            }
        } catch (ClientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("billing_sync_debounce_redis_degraded orderNo={} type={}",
                    orderNo, ex.getClass().getSimpleName());
        }
    }

    private void recordPostCloseProbeMetric(PaymentProviderType provider, String outcome) {
        meterRegistry.counter("verse.billing.post_close_probe.total",
                "provider", provider == null ? "UNKNOWN" : provider.name(),
                "outcome", outcome).increment();
    }
}
