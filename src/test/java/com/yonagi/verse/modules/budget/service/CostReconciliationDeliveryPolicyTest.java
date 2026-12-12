package com.yonagi.verse.modules.budget.service;

import com.yonagi.verse.common.async.api.DomainEvent;
import com.yonagi.verse.common.async.api.DomainEventDelivery;
import com.yonagi.verse.modules.budget.infra.messaging.event.CostReconciliationControlEvent;
import com.yonagi.verse.modules.budget.infra.messaging.event.CostReconciliationTaskEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 {@link CostReconciliationDeliveryPolicy} 对对账任务与控制事件的投递校验规则。
 */
class CostReconciliationDeliveryPolicyTest {

    private static final String TASK_TOPIC = "verse-cost-reconciliation-task";
    private static final String CONTROL_TOPIC = "verse-cost-reconciliation-control";
    private static final LocalDateTime RETRY_UNTIL = LocalDateTime.of(2026, 12, 12, 20, 0);

    private final CostReconciliationDeliveryPolicy policy =
            new CostReconciliationDeliveryPolicy(TASK_TOPIC, CONTROL_TOPIC);

    @Test
    void supportsOnlyReconciliationTaskAndControlEvents() {
        assertTrue(policy.supports(CostReconciliationTaskEvent.TYPE));
        assertTrue(policy.supports(CostReconciliationControlEvent.TYPE));
        assertFalse(policy.supports("OTHER_EVENT"));
        assertFalse(policy.supports(null));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 14, 18})
    void acceptsValidTaskAndControlDeliveriesAcrossDelayBounds(int delayLevel) {
        CostReconciliationTaskEvent taskEvent = taskEvent("e".repeat(64));
        DomainEventDelivery taskDelivery = new DomainEventDelivery(TASK_TOPIC, delayLevel, RETRY_UNTIL);
        assertDoesNotThrow(() -> policy.validateEnqueueOnce(taskEvent, 100L, taskDelivery));

        CostReconciliationControlEvent controlEvent = controlEvent("ctrl-1");
        DomainEventDelivery controlDelivery = new DomainEventDelivery(CONTROL_TOPIC, delayLevel, RETRY_UNTIL);
        assertDoesNotThrow(() -> policy.validateEnqueueOnce(controlEvent, null, controlDelivery));
    }

    @Test
    void rejectsUnsupportedEventTypeAndTenantScopeViolations() {
        DomainEvent unsupported = new DomainEvent() {
            @Override
            public String eventType() {
                return "UNSUPPORTED_EVENT";
            }
        };
        unsupported.setEventId("evt-1");

        assertInvalid(() -> policy.validateEnqueueOnce(
                unsupported, 100L, new DomainEventDelivery(TASK_TOPIC, 0, RETRY_UNTIL)));
        assertInvalid(() -> policy.validateEnqueueOnce(
                taskEvent("task-1"), null, new DomainEventDelivery(TASK_TOPIC, 0, RETRY_UNTIL)));
        assertInvalid(() -> policy.validateEnqueueOnce(
                controlEvent("ctrl-1"), 100L, new DomainEventDelivery(CONTROL_TOPIC, 0, RETRY_UNTIL)));
    }

    @Test
    void rejectsMissingDeliveryFieldsWrongTopicInvalidDelayAndInvalidEventId() {
        CostReconciliationTaskEvent task = taskEvent("task-1");
        CostReconciliationControlEvent control = controlEvent("ctrl-1");

        assertInvalid(() -> policy.validateEnqueueOnce(task, 100L, null));
        assertInvalid(() -> policy.validateEnqueueOnce(
                task, 100L, new DomainEventDelivery(TASK_TOPIC, 0, null)));
        assertInvalid(() -> policy.validateEnqueueOnce(
                task, 100L, new DomainEventDelivery(CONTROL_TOPIC, 0, RETRY_UNTIL)));
        assertInvalid(() -> policy.validateEnqueueOnce(
                control, null, new DomainEventDelivery(TASK_TOPIC, 0, RETRY_UNTIL)));
        assertInvalid(() -> policy.validateEnqueueOnce(
                task, 100L, new DomainEventDelivery(TASK_TOPIC, null, RETRY_UNTIL)));
        assertInvalid(() -> policy.validateEnqueueOnce(
                task, 100L, new DomainEventDelivery(TASK_TOPIC, -1, RETRY_UNTIL)));
        assertInvalid(() -> policy.validateEnqueueOnce(
                task, 100L, new DomainEventDelivery(TASK_TOPIC, 19, RETRY_UNTIL)));
        assertInvalid(() -> policy.validateEnqueueOnce(
                taskEvent(null), 100L, new DomainEventDelivery(TASK_TOPIC, 0, RETRY_UNTIL)));
        assertInvalid(() -> policy.validateEnqueueOnce(
                taskEvent("x".repeat(65)), 100L, new DomainEventDelivery(TASK_TOPIC, 0, RETRY_UNTIL)));
    }

    private static CostReconciliationTaskEvent taskEvent(String eventId) {
        CostReconciliationTaskEvent event = new CostReconciliationTaskEvent();
        event.setEventId(eventId);
        return event;
    }

    private static CostReconciliationControlEvent controlEvent(String eventId) {
        CostReconciliationControlEvent event = new CostReconciliationControlEvent();
        event.setEventId(eventId);
        return event;
    }

    private static void assertInvalid(org.junit.jupiter.api.function.Executable call) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, call);
        assertEquals("invalid reconciliation delivery", ex.getMessage());
    }
}
