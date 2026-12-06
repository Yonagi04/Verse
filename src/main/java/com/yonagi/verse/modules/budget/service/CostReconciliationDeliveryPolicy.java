package com.yonagi.verse.modules.budget.service;

import com.yonagi.verse.common.async.api.DomainEvent;
import com.yonagi.verse.common.async.api.DomainEventDelivery;
import com.yonagi.verse.common.async.api.DomainEventDeliveryPolicy;
import com.yonagi.verse.modules.budget.infra.messaging.event.CostReconciliationControlEvent;
import com.yonagi.verse.modules.budget.infra.messaging.event.CostReconciliationTaskEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 成本对账任务与控制事件的专用投递校验策略。 */
@Component
public class CostReconciliationDeliveryPolicy implements DomainEventDeliveryPolicy {

    private final String taskTopic;
    private final String controlTopic;

    public CostReconciliationDeliveryPolicy(
            @Value("${verse.llm.cost-reconciliation.task-topic:verse-cost-reconciliation-task}")
            String taskTopic,
            @Value("${verse.llm.cost-reconciliation.control-topic:verse-cost-reconciliation-control}")
            String controlTopic) {
        this.taskTopic = taskTopic;
        this.controlTopic = controlTopic;
    }

    @Override
    public boolean supports(String eventType) {
        return CostReconciliationTaskEvent.TYPE.equals(eventType)
                || CostReconciliationControlEvent.TYPE.equals(eventType);
    }

    @Override
    public void validateEnqueueOnce(DomainEvent event, Long tenantId, DomainEventDelivery delivery) {
        boolean task = CostReconciliationTaskEvent.TYPE.equals(event.eventType());
        boolean control = CostReconciliationControlEvent.TYPE.equals(event.eventType());
        if ((!task && !control) || (task && tenantId == null) || (control && tenantId != null)
                || delivery == null || delivery.retryUntil() == null
                || !Objects.equals(delivery.destination(), task ? taskTopic : controlTopic)
                || delivery.delayLevel() == null || delivery.delayLevel() < 0 || delivery.delayLevel() > 18
                || event.getEventId() == null || event.getEventId().length() > 64) {
            throw new IllegalArgumentException("invalid reconciliation delivery");
        }
    }
}
