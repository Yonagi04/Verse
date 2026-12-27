package com.yonagi.verse.modules.usage.service;

import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.api.CostStatus;
import com.yonagi.verse.modules.usage.infra.entity.TokenUsageDO;
import com.yonagi.verse.modules.usage.infra.entity.TokenUsageCostDO;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageCostMapper;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageMapper;
import com.yonagi.verse.modules.usage.api.CostResult;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DuplicateKeyException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TokenUsageEventHandlerTest {
    @Test
    void springSelectsProductionConstructorWhenMultipleConstructorsExist() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(TokenUsageMapper.class, () -> mock(TokenUsageMapper.class));
            context.registerBean(TokenUsageCostMapper.class, () -> mock(TokenUsageCostMapper.class));
            context.registerBean(com.yonagi.verse.modules.identity.api.UserDirectoryPort.class,
                    () -> new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(activeUsers()));
            context.registerBean(com.yonagi.verse.modules.usage.service.UserModelUsageProjectionService.class, () -> mock(com.yonagi.verse.modules.usage.service.UserModelUsageProjectionService.class));
            context.register(TokenUsageEventHandler.class);

            context.refresh();

            assertNotNull(context.getBean(TokenUsageEventHandler.class));
        }
    }

    @Test
    void preservesNormalizedSnapshotInFact() {
        TokenUsageMapper mapper = mock(TokenUsageMapper.class);
        TokenUsageEventHandler handler = handler(mapper, null);
        TokenUsageEvent event = validEvent();

        handler.onEvent(event);

        ArgumentCaptor<TokenUsageDO> captor = ArgumentCaptor.forClass(TokenUsageDO.class);
        verify(mapper).insert(captor.capture());
        TokenUsageDO fact = captor.getValue();
        assertEquals(event.getEventId(), fact.getEventId());
        assertEquals(12L, fact.getNormalizedTotalTokens());
        assertEquals("openai-compatible", fact.getUsageParser());
        assertEquals(new BigDecimal("0.1"), fact.getEstimatedCostFen());
        assertEquals(LocalDateTime.of(2026,9,6,9,2,3),fact.getRequestStartedAt());
        assertNull(fact.getRequestedModel());
        assertNull(fact.getRouteStrategy());

        TokenUsageEvent routedEvent = validEvent();
        routedEvent.setRequestedModel("auto:cost");
        routedEvent.setRouteStrategy("COST_FIRST");
        handler.onEvent(routedEvent);
        ArgumentCaptor<TokenUsageDO> routedCaptor = ArgumentCaptor.forClass(TokenUsageDO.class);
        verify(mapper, times(2)).insert(routedCaptor.capture());
        assertEquals("auto:cost", routedCaptor.getAllValues().get(1).getRequestedModel());
        assertEquals("COST_FIRST", routedCaptor.getAllValues().get(1).getRouteStrategy());
    }

    @Test
    void preservesTypedNonTokenMeasurementsWithoutInventingTokens() {
        TokenUsageMapper mapper = mock(TokenUsageMapper.class);
        TokenUsageEvent event = validEvent();
        event.setOperation("IMAGE_GENERATION");
        event.setImageCount(2);
        event.setPromptTokens(null);
        event.setCompletionTokens(null);
        event.setTotalTokens(null);
        event.setNormalizedUsage(null);
        event.setUsageSource("UNKNOWN");
        event.setCostResult(CostResult.of(CostStatus.UNPRICED));
        handler(mapper, null).onEvent(event);
        ArgumentCaptor<TokenUsageDO> captor = ArgumentCaptor.forClass(TokenUsageDO.class);
        verify(mapper).insert(captor.capture());
        assertEquals("IMAGE_GENERATION", captor.getValue().getOperation());
        assertEquals(2, captor.getValue().getImageCount());
        assertNull(captor.getValue().getTotalTokens());
    }

    @Test
    void playgroundUsageKeepsTenantAndUserWithoutInventingApiKey() {
        TokenUsageMapper mapper = mock(TokenUsageMapper.class);
        TokenUsageEvent event = validEvent();
        event.setSource("PLAYGROUND");
        event.setApiKeyId(null);

        handler(mapper, null).onEvent(event);

        ArgumentCaptor<TokenUsageDO> captor = ArgumentCaptor.forClass(TokenUsageDO.class);
        verify(mapper).insert(captor.capture());
        assertEquals("PLAYGROUND", captor.getValue().getSource());
        assertNull(captor.getValue().getApiKeyId());
        assertEquals(2L, captor.getValue().getTenantId());
        assertEquals(1L, captor.getValue().getUserId());
    }

    @Test
    void rejectsSourceAndApiKeyMismatch() {
        TokenUsageEvent event = validEvent();
        event.setSource("PLAYGROUND");
        assertThrows(IllegalArgumentException.class,
                () -> handler(mock(TokenUsageMapper.class), null).onEvent(event));
    }

    @Test
    void persistsUsageAndCostAsACompletePair() {
        TokenUsageMapper usageMapper=mock(TokenUsageMapper.class);
        TokenUsageCostMapper costMapper=mock(TokenUsageCostMapper.class);
        doAnswer(invocation->{invocation.<TokenUsageDO>getArgument(0).setId(99L);return 1;}).when(usageMapper).insert(any());
        handler(usageMapper,costMapper).onEvent(validEvent());
        ArgumentCaptor<TokenUsageCostDO> captor=ArgumentCaptor.forClass(TokenUsageCostDO.class);
        verify(costMapper).insert(captor.capture());
        assertEquals(99L,captor.getValue().getUsageId());
        assertEquals(CostStatus.CALCULATED.name(),captor.getValue().getCostStatus());
        assertEquals(0,captor.getValue().getEstimatedCostFen().compareTo(new BigDecimal("0.1")));
    }

    @Test
    void duplicateEventIsAcknowledgedButOtherUniqueConflictPropagates() {
        TokenUsageMapper mapper = mock(TokenUsageMapper.class);
        TokenUsageEventHandler handler = handler(mapper, null);
        TokenUsageEvent event = validEvent();
        doThrow(new DuplicateKeyException("duplicate")).when(mapper).insert(any());
        when(mapper.countByEventId(event.getEventId())).thenReturn(1L);
        assertDoesNotThrow(() -> handler.onEvent(event));

        when(mapper.countByEventId(event.getEventId())).thenReturn(0L);
        assertThrows(DuplicateKeyException.class, () -> handler.onEvent(event));
    }

    @Test
    void invalidPayloadPropagatesForRocketMqRetry() {
        TokenUsageEventHandler handler = handler(mock(TokenUsageMapper.class), null);
        assertThrows(IllegalArgumentException.class, () -> handler.onEvent(new TokenUsageEvent()));
    }

    @Test
    void transientDatabaseFailurePropagatesForRocketMqRetry() {
        TokenUsageMapper mapper = mock(TokenUsageMapper.class);
        doThrow(new IllegalStateException("database unavailable")).when(mapper).insert(any());
        TokenUsageEventHandler handler = handler(mapper, null);
        assertThrows(IllegalStateException.class, () -> handler.onEvent(validEvent()));
    }

    private static com.yonagi.verse.modules.identity.infra.mapper.UserMapper activeUsers() {
        var users = mock(com.yonagi.verse.modules.identity.infra.mapper.UserMapper.class);
        var active = new com.yonagi.verse.modules.identity.infra.entity.UserDO();
        active.setStatus(1); active.setDelFlag(0);
        when(users.lockResourceOwner(anyLong())).thenReturn(active);
        return users;
    }

    private TokenUsageEventHandler handler(TokenUsageMapper mapper, TokenUsageCostMapper costs) {
        return new TokenUsageEventHandler(mapper, costs,
                new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(activeUsers()),
                mock(com.yonagi.verse.modules.usage.service.UserModelUsageProjectionService.class));
    }

    @Test
    void closedAndMissingUsersCannotRecreateUsageAfterCleanup() {
        var users = activeUsers();
        var closed = new com.yonagi.verse.modules.identity.infra.entity.UserDO();
        closed.setStatus(2); closed.setDelFlag(1);
        var usage = mock(TokenUsageMapper.class);
        var costs = mock(TokenUsageCostMapper.class);
        when(users.lockResourceOwner(1L)).thenReturn(closed).thenReturn(null);
        var handler = new TokenUsageEventHandler(usage, costs,
                new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(users),
                mock(com.yonagi.verse.modules.usage.service.UserModelUsageProjectionService.class));
        handler.onEvent(validEvent());
        handler.onEvent(validEvent());
        verifyNoInteractions(usage, costs);
    }

    private TokenUsageEvent validEvent() {
        TokenUsageEvent event = new TokenUsageEvent();
        event.setUserId(1L);
        event.setTenantId(2L);
        event.setApiKeyId(3L);
        event.setServiceId(4L);
        event.setModel("model");
        event.setStatus("SUCCESS");
        event.setUsageSource("EXACT");
        event.setRequestStartedAt(Instant.parse("2026-09-06T01:02:03Z"));
        event.setNormalizedUsage(new UsageBreakdown(10L, 2L, 0L, 2L, 12L,
                "EXACT", "openai-compatible", null, true));
        event.setCostResult(new CostResult(CostStatus.CALCULATED, new BigDecimal("0.1")));
        return event;
    }
}
