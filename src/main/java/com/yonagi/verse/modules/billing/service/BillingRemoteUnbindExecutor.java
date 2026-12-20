package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.BillingRemoteUnbindMode;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindResult;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Collection;

/**
 * 订阅远程解绑非阻塞执行器（严格在数据库事务提交后执行；失败保留 {@code pending_remote_unbind=1} 由后台定时指数退避补偿）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingRemoteUnbindExecutor {

    private static final int ALERT_RETRY_THRESHOLD = 5;

    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingGatewayRegistry gatewayRegistry;
    private final BillingSubscriptionTxService subscriptionTxService;
    private final MeterRegistry meterRegistry;

    /** 按订阅号批量执行远程解约（单条失败不抛出，交后台定时补偿）。 */
    public void executeUnbindAll(Collection<String> subscriptionNos) {
        if (subscriptionNos == null || subscriptionNos.isEmpty()) {
            return;
        }
        for (String subNo : subscriptionNos) {
            if (subNo != null && !subNo.isBlank()) {
                executeUnbindBySubscriptionNo(subNo.trim());
            }
        }
    }

    /** 按订阅号加载最新快照并执行远程解约。 */
    public void executeUnbindBySubscriptionNo(String subscriptionNo) {
        if (subscriptionNo == null || subscriptionNo.isBlank()) {
            return;
        }
        BillingSubscriptionDO latest = subscriptionMapper.selectBySubscriptionNo(subscriptionNo.trim());
        if (latest != null) {
            executeUnbind(latest);
        }
    }

    /** 对单条处于 {@code pending_remote_unbind=1} 的订阅执行渠道远程解约。 */
    public void executeUnbind(BillingSubscriptionDO sub) {
        if (sub == null || !Integer.valueOf(1).equals(sub.getPendingRemoteUnbind())) {
            return;
        }
        PaymentProviderType provider = PaymentProviderType.fromCode(sub.getProvider());
        RecurringPaymentGateway gateway = gatewayRegistry.findRecurringSettlementGateway(provider);
        if (gateway == null) {
            scheduleRetryAndLog(sub, "GATEWAY_NOT_CONFIGURED", "渠道结算凭据未就绪");
            return;
        }
        BillingRemoteUnbindMode mode = BillingRemoteUnbindMode.fromCodeOrImmediate(sub.getRemoteUnbindMode());
        String idempotencyKey = "unbind-" + sub.getSubscriptionNo() + "-" + mode.name();
        GatewayUnbindCommand command = new GatewayUnbindCommand(
                sub.getSubscriptionNo(),
                sub.getProviderSubscriptionId(),
                mode == BillingRemoteUnbindMode.IMMEDIATE ? sub.getProviderLatestInvoiceId() : null,
                mode,
                idempotencyKey);
        try {
            GatewayUnbindResult result = gateway.unbindSubscription(command);
            if (result != null && (result.state() == GatewayUnbindResult.UnbindState.CONFIRMED
                    || result.state() == GatewayUnbindResult.UnbindState.ALREADY_UNBOUND)) {
                subscriptionTxService.markRemoteUnboundTx(sub.getSubscriptionNo(), sub.getVersion());
                recordMetric(sub.getProvider(), result.state().name().toLowerCase());
                log.info("billing_subscription_remote_unbound subNo={} tenantId={} provider={} mode={} state={}",
                        sub.getSubscriptionNo(), sub.getTenantId(), sub.getProvider(), mode.name(), result.state());
                return;
            }
            scheduleRetryAndLog(sub,
                    result == null ? "NULL_RESULT" : result.failureCode(),
                    result == null ? "远程解约返回空" : result.failureMessage());
        } catch (RuntimeException ex) {
            scheduleRetryAndLog(sub, ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    private void scheduleRetryAndLog(BillingSubscriptionDO sub, String failureCode, String failureMessage) {
        int currentRetry = sub.getRemoteUnbindRetryCount() == null ? 0 : sub.getRemoteUnbindRetryCount();
        int nextRetryCount = subscriptionTxService.scheduleRemoteUnbindRetryTx(
                sub.getSubscriptionNo(), sub.getVersion(), currentRetry);
        recordMetric(sub.getProvider(), "retry_scheduled");
        if (nextRetryCount >= ALERT_RETRY_THRESHOLD) {
            log.error("billing_subscription_remote_unbind_alert subNo={} tenantId={} provider={} "
                            + "providerSubId={} retryCount={} failureCode={} failureMessage={}",
                    sub.getSubscriptionNo(), sub.getTenantId(), sub.getProvider(),
                    sub.getProviderSubscriptionId(), nextRetryCount, failureCode, failureMessage);
        } else {
            log.warn("billing_subscription_remote_unbind_retry subNo={} tenantId={} provider={} "
                            + "retryCount={} failureCode={}",
                    sub.getSubscriptionNo(), sub.getTenantId(), sub.getProvider(), nextRetryCount, failureCode);
        }
    }

    private void recordMetric(String provider, String outcome) {
        meterRegistry.counter("verse.billing.subscription.unbind_compensation.total",
                "provider", provider == null ? "UNKNOWN" : provider,
                "outcome", outcome).increment();
    }
}
