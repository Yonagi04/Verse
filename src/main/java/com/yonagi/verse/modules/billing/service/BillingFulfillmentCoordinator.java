package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.BillingOrderStatus;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentCommand;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentResult;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 支付入账后的履约编排器（统一衔接 TX2 租户幂等履约与 TX3 订单完结/冲突非阻塞自动退款）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingFulfillmentCoordinator {

    private final TenantPlanFulfillmentPort tenantFulfillmentPort;
    private final BillingOrderTxService txService;
    private final BillingRefundCoordinator refundCoordinator;
    private final BillingOrderMapper orderMapper;

    /**
     * 对已处于 {@code PAID} 状态的订单执行 TX2 幂等履约并推进 TX3 终态。
     *
     * <p>若 TX2 遭遇 DB/锁/{@code QueryWriteInterceptor} Redis 栅栏等瞬时异常，本方法不吞异常，
     * 订单保持 {@code PAID} 供 Webhook 重试或定时补偿重放；若 TX2 返回永久业务冲突，
     * TX3 提交退款任务后在本方法内非阻塞尝试即时退款，退款异常绝不向外抛出破坏 Webhook 200。</p>
     *
     * @param paidOrder      已落库 PAID 的订单快照
     * @param webhookEventId 关联的回调事件 ID（非回调触发时为 {@code null}）
     * @return 推进后的最新订单快照
     */
    public BillingOrderDO fulfillPaidOrder(BillingOrderDO paidOrder, Long webhookEventId) {
        if (paidOrder == null || !BillingOrderStatus.PAID.name().equals(paidOrder.getStatus())) {
            return paidOrder;
        }
        TenantPlanTier targetPlan = TenantPlanTier.fromCode(paidOrder.getTargetPlanTier());
        TenantPlanFulfillmentCommand command = new TenantPlanFulfillmentCommand(
                paidOrder.getOrderNo(),
                paidOrder.getTenantId(),
                paidOrder.getOperatorId(),
                paidOrder.getOrderType(),
                targetPlan,
                paidOrder.getBillingCycle());

        TenantPlanFulfillmentResult result = tenantFulfillmentPort.fulfillPaidOrder(command);
        if (result.outcome() == TenantPlanFulfillmentResult.Outcome.PERMANENT_CONFLICT) {
            BillingOrderTxService.FulfillConflictTxResult conflict = txService.markRefundAfterFulfillConflictTx(
                    paidOrder.getOrderNo(), paidOrder.getVersion(), result.conflictReason(), webhookEventId);
            if (conflict.refundId() != null) {
                refundCoordinator.executeRefundIfEnabled(conflict.refundId());
                BillingOrderDO refreshed = orderMapper.selectByOrderNo(paidOrder.getOrderNo());
                return refreshed == null ? conflict.order() : refreshed;
            }
            return conflict.order();
        }

        BillingOrderDO fulfilled = txService.markFulfilledTx(
                paidOrder.getOrderNo(), paidOrder.getVersion(), webhookEventId);
        log.info("billing_order_fulfilled orderNo={} tenantId={} oldPlan={} newPlan={} planVersion={} planExpireAt={}",
                paidOrder.getOrderNo(), paidOrder.getTenantId(),
                result.oldPlan(), result.newPlan(), result.planVersion(), result.planExpireAt());
        return fulfilled;
    }
}
