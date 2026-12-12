package com.yonagi.verse.modules.usage.domain;

/** 计费用量事件 Outbox 状态。 */
public enum UsageOutboxStatus {
    PENDING,
    CLAIMED,
    RETRY,
    FAILED,
    PUBLISHED
}
