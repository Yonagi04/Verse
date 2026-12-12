package com.yonagi.verse.modules.usage.api;


/**
 * 用量事实稳定事件标识解析端口，由预算域实现以复用同一调用已分配的事件 ID。
 */
public interface UsageEventIdResolver {

    /** 解析或复用指定用量事件对应的稳定 eventId，不改变预算状态。 */
    String usageEventId(TokenUsageEvent event);
}
