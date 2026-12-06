package com.yonagi.verse.common.async.api;

/**
 * 扩展可靠事件投递校验策略，隔离 Outbox 基础设施与特定业务事件契约。
 */
public interface DomainEventDeliveryPolicy {

    /** 判断本策略是否负责校验该事件类型。 */
    boolean supports(String eventType);

    /** 校验带自定义投递目标的幂等入队请求；不合法时抛出 {@link IllegalArgumentException}。 */
    void validateEnqueueOnce(DomainEvent event, Long tenantId, DomainEventDelivery delivery);
}
