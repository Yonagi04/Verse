package com.yonagi.verse.modules.usage.service;

import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.modules.usage.api.TokenUsageEventPublisher;
import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.api.UsageOutboxProperties;
import com.yonagi.verse.modules.usage.domain.UsageOutboxStatus;
import com.yonagi.verse.modules.usage.infra.entity.TokenUsageOutboxDO;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageOutboxMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/** 先写本地 Outbox、再由 Relay 异步发送 RocketMQ。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DurableTokenUsageEventPublisher implements TokenUsageEventPublisher {
    private final TokenUsageOutboxMapper outboxMapper;
    private final UsageOutboxProperties properties;
    private final UsageOutboxMetrics metrics;
    private final UserDirectoryPort users;

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void publish(TokenUsageEvent event) {
        if (!properties.isEnabled()) {
            log.warn("[usage-outbox] 功能开关已关闭，未暂存事件: eventId={}", event.getEventId());
            return;
        }
        try {
            if (event == null || event.getUserId() == null) throw new IllegalArgumentException("用量事件缺少用户");
            var owner = users.lockResourceOwner(event.getUserId()).orElse(null);
            if (owner == null) throw new IllegalStateException("用量用户不存在");
            if (Integer.valueOf(2).equals(owner.status()) || !Integer.valueOf(0).equals(owner.delFlag())) return;
            LocalDateTime now = LocalDateTime.now();
            TokenUsageOutboxDO row = new TokenUsageOutboxDO();
            row.setEventId(event.getEventId());
            row.setTenantId(event.getTenantId());
            row.setUserId(event.getUserId());
            row.setEventType(event.eventType());
            row.setMessageKey(event.getKey());
            row.setPayloadJson(JSON.toJSONString(event));
            row.setStatus(UsageOutboxStatus.PENDING.name());
            row.setAttemptCount(0);
            row.setNextRetryAt(now);
            row.setCreateTime(now);
            row.setUpdateTime(now);
            outboxMapper.insert(row);
            metrics.staged();
        } catch (RuntimeException e) {
            metrics.stagingFailed();
            log.error("[usage-outbox] 计费用量事件暂存失败: eventId={}, tenantId={}",
                    event.getEventId(), event.getTenantId(), e);
            throw e;
        }
    }
}
