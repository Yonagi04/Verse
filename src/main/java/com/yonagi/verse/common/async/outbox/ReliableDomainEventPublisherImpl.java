package com.yonagi.verse.common.async.outbox;

import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.common.async.api.DomainEvent;
import com.yonagi.verse.common.async.api.DomainEventDelivery;
import com.yonagi.verse.common.async.api.DomainEventDeliveryPolicy;
import com.yonagi.verse.common.async.api.ReliableDomainEventPublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/** 与调用方业务修改在同一事务内写入 Outbox。 */
@Slf4j
@Component
public class ReliableDomainEventPublisherImpl implements ReliableDomainEventPublisher {
    private final DomainEventOutboxMapper mapper;
    private final DomainOutboxMetrics metrics;
    private final List<DomainEventDeliveryPolicy> deliveryPolicies;

    public ReliableDomainEventPublisherImpl(DomainEventOutboxMapper mapper, DomainOutboxMetrics metrics) {
        this(mapper, metrics, List.of());
    }

    @Autowired
    public ReliableDomainEventPublisherImpl(DomainEventOutboxMapper mapper, DomainOutboxMetrics metrics,
                                            List<DomainEventDeliveryPolicy> deliveryPolicies) {
        this.mapper = mapper;
        this.metrics = metrics;
        this.deliveryPolicies = deliveryPolicies == null ? List.of() : List.copyOf(deliveryPolicies);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void enqueueOnce(DomainEvent event, Long tenantId, DomainEventDelivery delivery) {
        DomainEventDeliveryPolicy policy = findPolicy(event == null ? null : event.eventType());
        if (policy == null) {
            throw new IllegalArgumentException("invalid reconciliation delivery");
        }
        policy.validateEnqueueOnce(event, tenantId, delivery);
        String payload = JSON.toJSONString(event);
        String hash = DomainEventPayload.hash(payload);
        DomainEventOutboxDO row = new DomainEventOutboxDO();
        row.setEventId(event.getEventId());
        row.setTenantId(tenantId);
        row.setEventType(event.eventType());
        row.setMessageKey(event.getKey());
        row.setPayloadJson(payload);
        row.setPayloadHash(hash);
        row.setDestination(delivery.destination());
        row.setDelayLevel(delivery.delayLevel());
        row.setRetryUntil(delivery.retryUntil());
        row.setStatus(DomainEventOutboxStatus.PENDING.name());
        row.setAttemptCount(0);
        LocalDateTime now = LocalDateTime.now();
        row.setNextRetryAt(now);
        row.setCreateTime(now);
        row.setUpdateTime(now);
        mapper.insertOnce(row);
        DomainEventOutboxDO stored = mapper.byEvent(event.getEventId());
        if (stored == null || !Objects.equals(hash, stored.getPayloadHash())
                || !Objects.equals(tenantId, stored.getTenantId())
                || !Objects.equals(delivery.destination(), stored.getDestination())
                || !Objects.equals(delivery.delayLevel(), stored.getDelayLevel())
                || !Objects.equals(delivery.retryUntil(), stored.getRetryUntil())) {
            throw new IllegalStateException("reconciliation event identity conflict");
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void publish(DomainEvent event, Long tenantId) {
        if (tenantId == null || findPolicy(event == null ? null : event.eventType()) != null) {
            throw new IllegalArgumentException("tenant event requires default delivery");
        }
        try {
            LocalDateTime now = LocalDateTime.now();
            DomainEventOutboxDO row = new DomainEventOutboxDO();
            row.setEventId(event.getEventId());
            row.setTenantId(tenantId);
            row.setEventType(event.eventType());
            row.setMessageKey(event.getKey());
            row.setPayloadJson(JSON.toJSONString(event));
            row.setStatus(DomainEventOutboxStatus.PENDING.name());
            row.setAttemptCount(0);
            row.setNextRetryAt(now);
            row.setCreateTime(now);
            row.setUpdateTime(now);
            mapper.insert(row);
            metrics.staged();
        } catch (RuntimeException e) {
            metrics.stagingFailed();
            log.error("[domain-outbox] 暂存失败: eventId={}, tenantId={}", event.getEventId(), tenantId, e);
            throw e;
        }
    }

    private DomainEventDeliveryPolicy findPolicy(String eventType) {
        if (eventType == null) {
            return null;
        }
        for (DomainEventDeliveryPolicy policy : deliveryPolicies) {
            if (policy.supports(eventType)) {
                return policy;
            }
        }
        return null;
    }
}
