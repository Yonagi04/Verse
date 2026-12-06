package com.yonagi.verse.modules.usage.service;

import com.yonagi.verse.modules.usage.api.UsageOutboxProperties;
import com.yonagi.verse.modules.usage.api.UserModelUsageFactPublisher;
import com.yonagi.verse.modules.usage.infra.config.UserModelUsageProperties;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.support.UserUsageTestFixtures;
import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.common.config.*;
import com.yonagi.verse.common.convention.exception.*;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.budget.service.CostBudgetService;
import org.junit.jupiter.api.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserModelUsageAvailabilityTest {
    @BeforeEach void tables() { UserUsageTestFixtures.tables(); }
    @Test void selfAccessRejectsMissingDisabledDeletedAccountsWithoutRequiringTenant() {
        var users=mock(UserMapper.class); var flags=new UserModelUsageProperties(); var outbox=new UsageOutboxProperties();
        var access=new UserModelUsageAccessPolicy(new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(users),flags,outbox);
        assertTrue(access.collecting()); outbox.setEnabled(false); assertFalse(access.collecting());
        assertThrows(ClientException.class,()->access.read(null)); assertThrows(ClientException.class,()->access.lock(null));
        assertThrows(ClientException.class,()->access.read(1L)); assertThrows(ClientException.class,()->access.lock(1L));
        var user=UserUsageTestFixtures.user(); when(users.selectOne(any())).thenReturn(user); when(users.selectActiveUserForUpdate(1L)).thenReturn(user);
        assertEquals(user.getUserId(),access.read(1L).userId()); assertEquals(user.getUserId(),access.lock(1L).userId());
        user.setStatus(0); assertThrows(ClientException.class,()->access.read(1L)); user.setStatus(1); user.setDelFlag(1); assertThrows(ClientException.class,()->access.lock(1L));
    }
    @Test void collectionWithoutPricingKeepsCanonicalIdentityAndPropagatesDurableHandoffFailure() {
        var properties=new UserModelUsageProperties(); var enabled=new UsageOutboxProperties(); enabled.setEnabled(false); var outbox=mock(UsageOutboxStager.class); var budgets=mock(CostBudgetService.class);
        var publisher=new UserModelUsageFactPublisher(properties,enabled,outbox,budgets,UserUsageTestFixtures.TIME); var event=new TokenUsageEvent();
        publisher.publish(event); verifyNoInteractions(outbox,budgets);
        assertFalse(publisher.enabled());
        enabled.setEnabled(true); when(budgets.usageEventId(event)).thenReturn("canonical"); publisher.publish(event);
        assertEquals("canonical",event.getEventId()); assertEquals("canonical",event.getKey()); verify(outbox).stage(eq(event),contains("canonical"),any());
        doThrow(new IllegalStateException("database unavailable")).when(outbox).stage(any(),anyString(),any());
        assertThrows(IllegalStateException.class,()->publisher.publish(event)); verify(budgets,never()).settle(any());
    }
}
