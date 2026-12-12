package com.yonagi.verse.modules.budget.infra.messaging.handler;
import com.yonagi.verse.common.async.EventTag;
import com.yonagi.verse.common.async.api.DomainEventHandler;
import com.yonagi.verse.modules.budget.infra.messaging.event.LlmCostAlertEvent;
import com.yonagi.verse.modules.budget.service.LlmCostAlertDeliveryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
/** 新标签与旧 LLM_COST_ALERT handler 并存，恢复历史积压。 */
@Component @RequiredArgsConstructor
public class CostAlertEventHandler implements DomainEventHandler<LlmCostAlertEvent> {
    private final LlmCostAlertDeliveryService delivery;
    @Override public String eventType() { return EventTag.COST_ALERT; }
    @Override public Class<LlmCostAlertEvent> eventClass() { return LlmCostAlertEvent.class; }
    @Override public void onEvent(LlmCostAlertEvent event) { delivery.wake(event.getAlertEventId()); }
}
