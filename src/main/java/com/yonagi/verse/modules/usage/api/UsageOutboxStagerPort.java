package com.yonagi.verse.modules.usage.api;


import java.time.LocalDateTime;

/**
 * 用量 Outbox 事务内暂存端口，供预算结算事务在同一事务内可靠写入用量外发事件。
 */
public interface UsageOutboxStagerPort {

    /** 在调用方已有事务（MANDATORY）内暂存计费用量事件。 */
    void stage(TokenUsageEvent event, String payload, LocalDateTime now);
}
