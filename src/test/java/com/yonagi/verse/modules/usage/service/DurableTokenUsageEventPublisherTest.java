package com.yonagi.verse.modules.usage.service;

import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.api.UsageOutboxProperties;
import com.yonagi.verse.modules.usage.domain.UsageOutboxStatus;
import com.yonagi.verse.modules.usage.infra.entity.TokenUsageOutboxDO;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageOutboxMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DurableTokenUsageEventPublisherTest {
    @Test
    void stagesStableEventInPendingState() {
        TokenUsageOutboxMapper mapper = mock(TokenUsageOutboxMapper.class);
        UsageOutboxMetrics metrics = mock(UsageOutboxMetrics.class);
        UsageOutboxProperties properties = new UsageOutboxProperties();
        var users = mock(com.yonagi.verse.modules.identity.infra.mapper.UserMapper.class);
        var user = new com.yonagi.verse.modules.identity.infra.entity.UserDO();
        user.setStatus(1); user.setDelFlag(0);
        when(users.lockResourceOwner(8L)).thenReturn(user);
        DurableTokenUsageEventPublisher publisher = new DurableTokenUsageEventPublisher(mapper, properties, metrics,
                new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(users));
        TokenUsageEvent event = new TokenUsageEvent();
        event.setTenantId(7L);
        event.setUserId(8L);

        publisher.publish(event);

        ArgumentCaptor<TokenUsageOutboxDO> captor = ArgumentCaptor.forClass(TokenUsageOutboxDO.class);
        verify(mapper).insert(captor.capture());
        TokenUsageOutboxDO row = captor.getValue();
        assertEquals(event.getEventId(), row.getEventId());
        assertEquals(7L, row.getTenantId());
        assertEquals(8L, row.getUserId());
        assertEquals(UsageOutboxStatus.PENDING.name(), row.getStatus());
        assertTrue(row.getPayloadJson().contains(event.getEventId()));
        verify(metrics).staged();
    }
}
