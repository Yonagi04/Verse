package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.BillingOrderSource;
import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionCancelSource;
import com.yonagi.verse.modules.billing.domain.BillingSubscriptionSchedulePolicy;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayInvoiceQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentCommand;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 支付入账后的履约编排器（统一衔接 TX2 租户幂等履约、TX3 订单与订阅收口、冲突非阻塞自动退款及事务后远程解绑）。
 */
@Slf4j
@Service
public class BillingFulfillmentCoordinator {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final TenantPlanFulfillmentPort tenantFulfillmentPort;
    private final BillingOrderTxService txService;
    private final BillingRefundCoordinator refundCoordinator;
    private final BillingOrderMapper orderMapper;
    private final BillingSubscriptionMapper subscriptionMapper;
    private final BillingSubscriptionTxService subscriptionTxService;
    private final BillingRemoteUnbindExecutor remoteUnbindExecutor;
    private final BillingGatewayRegistry gatewayRegistry;
    private final TransactionTemplate tx3Template;
    private final Clock clock = Clock.system(SHANGHAI);

    @Autowired
    public BillingFulfillmentCoordinator(TenantPlanFulfillmentPort tenantFulfillmentPort,
                                         BillingOrderTxService txService,
                                         BillingRefundCoordinator refundCoordinator,
                                         BillingOrderMapper orderMapper,
                                         BillingSubscriptionMapper subscriptionMapper,
                                         BillingSubscriptionTxService subscriptionTxService,
                                         BillingRemoteUnbindExecutor remoteUnbindExecutor,
                                         ObjectProvider<BillingGatewayRegistry> gatewayRegistryProvider,
                                         ObjectProvider<PlatformTransactionManager> txManagerProvider) {
        this(tenantFulfillmentPort, txService, refundCoordinator, orderMapper, subscriptionMapper,
                subscriptionTxService, remoteUnbindExecutor,
                gatewayRegistryProvider == null ? null : gatewayRegistryProvider.getIfAvailable(),
                txManagerProvider == null ? null : txManagerProvider.getIfAvailable());
    }

    /** 兼容既有 7 参单测构造器。 */
    public BillingFulfillmentCoordinator(TenantPlanFulfillmentPort tenantFulfillmentPort,
                                         BillingOrderTxService txService,
                                         BillingRefundCoordinator refundCoordinator,
                                         BillingOrderMapper orderMapper,
                                         BillingSubscriptionMapper subscriptionMapper,
                                         BillingSubscriptionTxService subscriptionTxService,
                                         BillingRemoteUnbindExecutor remoteUnbindExecutor) {
        this(tenantFulfillmentPort, txService, refundCoordinator, orderMapper, subscriptionMapper,
                subscriptionTxService, remoteUnbindExecutor, (BillingGatewayRegistry) null, null);
    }

    /** 完整构造器（显式注入网关注册表与事务管理器）。 */
    public BillingFulfillmentCoordinator(TenantPlanFulfillmentPort tenantFulfillmentPort,
                                         BillingOrderTxService txService,
                                         BillingRefundCoordinator refundCoordinator,
                                         BillingOrderMapper orderMapper,
                                         BillingSubscriptionMapper subscriptionMapper,
                                         BillingSubscriptionTxService subscriptionTxService,
                                         BillingRemoteUnbindExecutor remoteUnbindExecutor,
                                         BillingGatewayRegistry gatewayRegistry,
                                         PlatformTransactionManager transactionManager) {
        this.tenantFulfillmentPort = tenantFulfillmentPort;
        this.txService = txService;
        this.refundCoordinator = refundCoordinator;
        this.orderMapper = orderMapper;
        this.subscriptionMapper = subscriptionMapper;
        this.subscriptionTxService = subscriptionTxService;
        this.remoteUnbindExecutor = remoteUnbindExecutor;
        this.gatewayRegistry = gatewayRegistry;
        if (transactionManager != null) {
            TransactionTemplate tpl = new TransactionTemplate(transactionManager);
            tpl.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            this.tx3Template = tpl;
        } else {
            this.tx3Template = null;
        }
    }

    /** 兼容既有 4 参单测构造器。 */
    public BillingFulfillmentCoordinator(TenantPlanFulfillmentPort tenantFulfillmentPort,
                                         BillingOrderTxService txService,
                                         BillingRefundCoordinator refundCoordinator,
                                         BillingOrderMapper orderMapper) {
        this(tenantFulfillmentPort, txService, refundCoordinator, orderMapper, null, null, null,
                (BillingGatewayRegistry) null, null);
    }

    /** 对已处于 {@code PAID} 状态的订单执行 TX2 幂等履约并推进 TX3 终态（无订阅上下文覆盖）。 */
    public BillingOrderDO fulfillPaidOrder(BillingOrderDO paidOrder, Long webhookEventId) {
        return fulfillPaidOrder(paidOrder, webhookEventId, SubscriptionFulfillmentContext.EMPTY);
    }

    /**
     * 对已处于 {@code PAID} 状态的订单执行 TX2 幂等履约（自动续费单透传渠道权威到期时间）并在同一本地事务内原子收口 TX3 订单与订阅终态（B-02）。
     */
    public BillingOrderDO fulfillPaidOrder(BillingOrderDO paidOrder,
                                           Long webhookEventId,
                                           SubscriptionFulfillmentContext subContext) {
        if (paidOrder == null || !BillingOrderStatus.PAID.name().equals(paidOrder.getStatus())) {
            return paidOrder;
        }
        SubscriptionFulfillmentContext ctx = enrichContextIfMissing(
                paidOrder, subContext == null ? SubscriptionFulfillmentContext.EMPTY : subContext);
        TenantPlanTier targetPlan = TenantPlanTier.fromCode(paidOrder.getTargetPlanTier());
        LocalDateTime authoritativeExpireAt = resolveAuthoritativeExpireAt(paidOrder, ctx);

        TenantPlanFulfillmentCommand command = new TenantPlanFulfillmentCommand(
                paidOrder.getOrderNo(),
                paidOrder.getTenantId(),
                paidOrder.getOperatorId(),
                paidOrder.getOrderType(),
                targetPlan,
                paidOrder.getBillingCycle(),
                authoritativeExpireAt);

        TenantPlanFulfillmentResult result = tenantFulfillmentPort.fulfillPaidOrder(command);
        if (result.outcome() == TenantPlanFulfillmentResult.Outcome.PERMANENT_CONFLICT) {
            BillingOrderTxService.FulfillConflictTxResult conflict = txService.markRefundAfterFulfillConflictTx(
                    paidOrder.getOrderNo(), paidOrder.getVersion(), result.conflictReason(), webhookEventId);
            handleConflictSubscriptionCleanup(paidOrder, ctx);
            if (conflict.refundId() != null) {
                refundCoordinator.executeRefundIfEnabled(conflict.refundId());
                BillingOrderDO refreshed = orderMapper.selectByOrderNo(paidOrder.getOrderNo());
                return refreshed == null ? conflict.order() : refreshed;
            }
            return conflict.order();
        }

        // B-02：将 markFulfilledTx 与 onOrderFulfilledTx 合并进同一个 READ_COMMITTED 本地计费事务（均不锁 t_tenant），
        // 避免订单先置 FULFILLED 清空 next_retry_at 而订阅推进失败引发支付宝双扣或旧订阅遗留。
        Tx3AtomicResult tx3Result = executeInTx3(() -> {
            BillingOrderDO fulfilledOrder = txService.markFulfilledTx(
                    paidOrder.getOrderNo(), paidOrder.getVersion(), webhookEventId);
            List<String> subsToUnbind = List.of();
            if (subscriptionTxService != null) {
                subsToUnbind = subscriptionTxService.onOrderFulfilledTx(
                        fulfilledOrder == null ? paidOrder : fulfilledOrder,
                        result,
                        ctx.providerSubscriptionId(),
                        ctx.providerCustomerId(),
                        ctx.periodStart(),
                        ctx.periodEnd());
            }
            return new Tx3AtomicResult(fulfilledOrder, subsToUnbind == null ? List.of() : subsToUnbind);
        });

        if (remoteUnbindExecutor != null && !tx3Result.subsToUnbind().isEmpty()) {
            remoteUnbindExecutor.executeUnbindAll(tx3Result.subsToUnbind());
        }
        log.info("billing_order_fulfilled orderNo={} tenantId={} oldPlan={} newPlan={} planVersion={} planExpireAt={}",
                paidOrder.getOrderNo(), paidOrder.getTenantId(),
                result.oldPlan(), result.newPlan(), result.planVersion(), result.planExpireAt());
        return tx3Result.order();
    }

    private Tx3AtomicResult executeInTx3(java.util.function.Supplier<Tx3AtomicResult> action) {
        if (tx3Template != null) {
            Tx3AtomicResult res = tx3Template.execute(status -> action.get());
            return res == null ? new Tx3AtomicResult(null, List.of()) : res;
        }
        return action.get();
    }

    /**
     * B-02 恢复补齐：当补偿任务或查单传入空订阅上下文恢复 PAID Stripe 自动续费单时，
     * 优先从本地订阅行读取已落盘协议 ID，缺失周期或协议 ID 时主动查 Stripe 补齐，严禁激活出 provider_subscription_id=NULL 的僵尸订阅。
     */
    private SubscriptionFulfillmentContext enrichContextIfMissing(BillingOrderDO paidOrder,
                                                                  SubscriptionFulfillmentContext ctx) {
        BillingOrderSource source = BillingOrderSource.fromCodeOrManual(paidOrder.getOrderSource());
        if (source == BillingOrderSource.MANUAL) {
            return ctx;
        }
        String subId = ctx.providerSubscriptionId();
        String custId = ctx.providerCustomerId();
        LocalDateTime start = ctx.periodStart();
        LocalDateTime end = ctx.periodEnd();

        if (subscriptionMapper != null && paidOrder.getSubscriptionNo() != null
                && (subId == null || subId.isBlank() || custId == null || custId.isBlank())) {
            BillingSubscriptionDO sub = subscriptionMapper.selectBySubscriptionNo(paidOrder.getSubscriptionNo());
            if (sub != null) {
                if ((subId == null || subId.isBlank()) && sub.getProviderSubscriptionId() != null) {
                    subId = sub.getProviderSubscriptionId();
                }
                if ((custId == null || custId.isBlank()) && sub.getProviderCustomerId() != null) {
                    custId = sub.getProviderCustomerId();
                }
            }
        }

        PaymentProviderType provider = PaymentProviderType.fromCode(paidOrder.getProvider());
        if (provider == PaymentProviderType.STRIPE && gatewayRegistry != null
                && (subId == null || subId.isBlank() || end == null)) {
            RecurringPaymentGateway gateway = gatewayRegistry.findRecurringSettlementGateway(provider);
            if (gateway != null) {
                try {
                    if (source == BillingOrderSource.AUTO_RENEW_INITIAL && paidOrder.getProviderSessionId() != null) {
                        GatewayOrderQueryResult queried = gateway.queryOrder(
                                paidOrder.getOrderNo(), paidOrder.getProviderSessionId(), paidOrder.getProviderTradeNo());
                        if (queried != null) {
                            if ((subId == null || subId.isBlank()) && queried.providerSubscriptionId() != null) {
                                subId = queried.providerSubscriptionId();
                            }
                            if ((custId == null || custId.isBlank()) && queried.providerCustomerId() != null) {
                                custId = queried.providerCustomerId();
                            }
                            if (start == null && queried.periodStart() != null) {
                                start = queried.periodStart();
                            }
                            if (end == null && queried.periodEnd() != null) {
                                end = queried.periodEnd();
                            }
                        }
                    } else if (source == BillingOrderSource.AUTO_RENEW_CYCLE && paidOrder.getProviderInvoiceId() != null) {
                        GatewayInvoiceQueryResult inv = gateway.queryInvoice(paidOrder.getProviderInvoiceId());
                        if (inv != null) {
                            if (start == null && inv.periodStart() != null) {
                                start = inv.periodStart();
                            }
                            if (end == null && inv.periodEnd() != null) {
                                end = inv.periodEnd();
                            }
                        }
                    }
                } catch (RuntimeException ex) {
                    log.warn("billing_fulfill_enrich_stripe_context_failed orderNo={} subNo={}",
                            paidOrder.getOrderNo(), paidOrder.getSubscriptionNo(), ex);
                }
            }
        }
        return new SubscriptionFulfillmentContext(subId, custId, start, end);
    }

    private LocalDateTime resolveAuthoritativeExpireAt(BillingOrderDO paidOrder, SubscriptionFulfillmentContext ctx) {
        BillingOrderSource source = BillingOrderSource.fromCodeOrManual(paidOrder.getOrderSource());
        if (source == BillingOrderSource.MANUAL) {
            return null;
        }
        PaymentProviderType provider = PaymentProviderType.fromCode(paidOrder.getProvider());
        if (provider == PaymentProviderType.STRIPE) {
            return ctx.periodEnd();
        }
        if (provider == PaymentProviderType.ALIPAY) {
            LocalDateTime now = LocalDateTime.now(clock);
            BillingSubscriptionDO sub = (subscriptionMapper != null && paidOrder.getSubscriptionNo() != null)
                    ? subscriptionMapper.selectBySubscriptionNo(paidOrder.getSubscriptionNo()) : null;
            if (source == BillingOrderSource.AUTO_RENEW_INITIAL) {
                LocalDate signDate = sub != null && sub.getCreateTime() != null
                        ? sub.getCreateTime().toLocalDate()
                        : (paidOrder.getCreateTime() != null
                        ? paidOrder.getCreateTime().toLocalDate() : now.toLocalDate());
                return BillingSubscriptionSchedulePolicy.resolveAlipayNextBillingAfterInitial(signDate);
            }
            if (source == BillingOrderSource.AUTO_RENEW_CYCLE && sub != null) {
                // B-13：以 sub.nextBillingAt 为基准推进，避免提前续费跨月跳月白送整月。
                LocalDateTime anchorBase = sub.getNextBillingAt() != null
                        ? sub.getNextBillingAt()
                        : (sub.getCurrentPeriodEnd() != null ? sub.getCurrentPeriodEnd() : now);
                int anchorDay = sub.getBillingAnchorDay() == null ? 1 : sub.getBillingAnchorDay();
                LocalDateTime nextBilling = BillingSubscriptionSchedulePolicy.resolveAlipayNextBillingAfterCycle(
                        anchorBase, anchorDay);
                if (!nextBilling.isAfter(now)) {
                    nextBilling = BillingSubscriptionSchedulePolicy.resolveAlipayNextBillingAfterCycle(
                            now, anchorDay);
                }
                return nextBilling;
            }
        }
        return ctx.periodEnd();
    }

    private void handleConflictSubscriptionCleanup(BillingOrderDO paidOrder, SubscriptionFulfillmentContext ctx) {
        if (subscriptionTxService == null || paidOrder.getSubscriptionNo() == null) {
            return;
        }
        if (BillingOrderSource.AUTO_RENEW_INITIAL.name().equals(paidOrder.getOrderSource())) {
            if (subscriptionMapper != null && ctx.providerSubscriptionId() != null
                    && !ctx.providerSubscriptionId().isBlank()) {
                BillingSubscriptionDO sub = subscriptionMapper.selectBySubscriptionNo(paidOrder.getSubscriptionNo());
                if (sub != null) {
                    subscriptionMapper.casBindProviderAgreement(
                            sub.getSubscriptionNo(), sub.getVersion(),
                            ctx.providerSubscriptionId(), ctx.providerCustomerId());
                }
            }
            List<String> unbind = subscriptionTxService.markSignFailedIfPendingTx(
                    paidOrder.getSubscriptionNo(), BillingSubscriptionCancelSource.INITIAL_SIGN_FAILED);
            if (remoteUnbindExecutor != null && !unbind.isEmpty()) {
                remoteUnbindExecutor.executeUnbindAll(unbind);
            }
            return;
        }
        // B-06：周期续费单遇永久履约冲突（如租户已停用/已降级/已升级）必须止损终止并解绑，防止次月继续月扣月退循环。
        if (BillingOrderSource.AUTO_RENEW_CYCLE.name().equals(paidOrder.getOrderSource())) {
            List<String> unbind = subscriptionTxService.terminateCycleOnPermanentConflictTx(
                    paidOrder.getSubscriptionNo(), BillingSubscriptionCancelSource.PLAN_EXPIRED_DOWNGRADED);
            if (remoteUnbindExecutor != null && !unbind.isEmpty()) {
                remoteUnbindExecutor.executeUnbindAll(unbind);
            }
        }
    }

    private record Tx3AtomicResult(BillingOrderDO order, List<String> subsToUnbind) {
    }

    /** 履约阶段附带的渠道订阅上下文快照。 */
    public record SubscriptionFulfillmentContext(
            String providerSubscriptionId,
            String providerCustomerId,
            LocalDateTime periodStart,
            LocalDateTime periodEnd) {

        /** 无订阅上下文空常量。 */
        public static final SubscriptionFulfillmentContext EMPTY =
                new SubscriptionFulfillmentContext(null, null, null, null);
    }
}
