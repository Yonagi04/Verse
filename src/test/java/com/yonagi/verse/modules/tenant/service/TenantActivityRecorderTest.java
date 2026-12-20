package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.modules.tenant.api.TenantActivityCategory;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.common.async.api.ReliableDomainEventPublisher;
import com.yonagi.verse.common.async.outbox.DomainOutboxProperties;
import com.yonagi.verse.common.enums.*;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TenantActivityRecorderTest {
    @BeforeAll static void initTableInfo(){
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(),"tenant-activity"),TenantDO.class);
    }
    @Test void disabledTenantSkipsOrdinaryEventButToggleIsAlwaysRecorded() {
        TenantMapper tenantMapper=mock(TenantMapper.class); ActorSnapshotResolver resolver=mock(ActorSnapshotResolver.class);
        ReliableDomainEventPublisher publisher=mock(ReliableDomainEventPublisher.class); DomainOutboxProperties properties=new DomainOutboxProperties();
        TenantDO tenant=new TenantDO(); tenant.setTenantId(20L); tenant.setActivityRecordingEnabled(0);
        when(tenantMapper.selectOne(any())).thenReturn(tenant); when(resolver.resolve(10L)).thenReturn(new ActorSnapshot(10L,"alice","小艾"));
        TenantActivityRecorder recorder=new TenantActivityRecorder(tenantMapper,resolver,publisher,properties);
        TenantActivityDraft draft=TenantActivityDraft.of(TenantActivityType.TENANT_PROFILE_UPDATED).actor(10L)
                .target(TenantActivityTargetType.TENANT,20L,"Verse").detail("changedFields",java.util.List.of("name"));
        assertFalse(recorder.record(20L,draft)); verifyNoInteractions(publisher);
        TenantActivityDraft toggle=TenantActivityDraft.of(TenantActivityType.ACTIVITY_RECORDING_ENABLED).actor(10L)
                .target(TenantActivityTargetType.TENANT,20L,"Verse").detail("changedFields",java.util.List.of("activityRecordingEnabled"));
        recorder.recordToggle(20L,toggle);
        ArgumentCaptor<com.yonagi.verse.common.async.api.DomainEvent> captor=ArgumentCaptor.forClass(com.yonagi.verse.common.async.api.DomainEvent.class);
        verify(publisher).publish(captor.capture(),eq(20L)); TenantActivityEvent event=(TenantActivityEvent)captor.getValue();
        assertEquals("20",event.getKey()); assertEquals("alice",event.getActorUsername()); assertEquals("小艾",event.getActorNickname());
    }

    @Test void systemActivityUsesCapturedSwitchIdentityAndOriginalTime() {
        var tenants=mock(TenantMapper.class); var actors=mock(ActorSnapshotResolver.class); var publisher=mock(ReliableDomainEventPublisher.class);
        var recorder=new TenantActivityRecorder(tenants,actors,publisher,new DomainOutboxProperties());
        var start = java.time.LocalDateTime.parse("2026-10-11T00:00:00");
        var end = start.plusDays(1);
        var triggered = start.plusHours(1);
        var disabled = new com.yonagi.verse.modules.tenant.api.SystemActivitySnapshot(
                false, "fixed-system-id", 2L, "LLM", null, 3L, "模型", "DAY", start, end, triggered, end);
        recorder.recordSystemSnapshot(disabled); verifyNoInteractions(publisher,tenants,actors);
        var enabled = new com.yonagi.verse.modules.tenant.api.SystemActivitySnapshot(
                true, "fixed-system-id", 2L, "LLM", null, 3L, "模型", "DAY", start, end, triggered, end);
        recorder.recordSystemSnapshot(enabled);
        var captured=ArgumentCaptor.forClass(com.yonagi.verse.common.async.api.DomainEvent.class); verify(publisher).publish(captured.capture(),eq(2L));
        var event=(TenantActivityEvent)captured.getValue(); assertEquals("fixed-system-id",event.getEventId());
        assertEquals("SYSTEM",event.getActorType()); assertNull(event.getActorUserId()); assertEquals("系统",event.getActorNickname());
        assertEquals("2026-10-12T00:00+08:00",event.getDetails().get("retryAt")); verifyNoInteractions(tenants,actors);
    }

    @Test void rejectsNonWhitelistedAndOversizedDetails() {
        assertThrows(IllegalArgumentException.class,()->TenantActivityDraft.of(TenantActivityType.LLM_SERVICE_CREATED).detail("apiKey","secret"));
        TenantMapper mapper=mock(TenantMapper.class); TenantDO tenant=new TenantDO(); tenant.setPlanTier("STANDARD"); tenant.setActivityRecordingEnabled(1); when(mapper.selectOne(any())).thenReturn(tenant);
        ActorSnapshotResolver resolver=mock(ActorSnapshotResolver.class); when(resolver.resolve(1L)).thenReturn(new ActorSnapshot(1L,"u","n"));
        DomainOutboxProperties properties=new DomainOutboxProperties(); properties.setDetailsMaxBytes(256);
        TenantActivityRecorder recorder=new TenantActivityRecorder(mapper,resolver,mock(ReliableDomainEventPublisher.class),properties);
        TenantActivityDraft draft=TenantActivityDraft.of(TenantActivityType.TENANT_SETTINGS_UPDATED).actor(1L)
                .detail("changedFields",java.util.List.of("x".repeat(300)));
        assertThrows(IllegalArgumentException.class,()->recorder.record(2L,draft));
    }

    @Test void detailCatalogueExcludesSecretsTokensHashesAndRequestHeaders() {
        String allowed = java.util.Arrays.stream(TenantActivityType.values())
                .flatMap(type -> type.allowedDetailKeys().stream())
                .map(String::toLowerCase)
                .distinct()
                .sorted()
                .collect(java.util.stream.Collectors.joining(","));
        assertFalse(allowed.contains("apikey"));
        assertFalse(allowed.contains("secret"));
        assertFalse(allowed.contains("token"));
        assertFalse(allowed.contains("hash"));
        assertFalse(allowed.contains("header"));
        assertFalse(allowed.contains("invitecode"));
    }

    @Test void activityCatalogueExcludesPersonalApiKeyActionsAndInviteCreation() {
        assertFalse(java.util.Arrays.stream(TenantActivityCategory.values())
                .anyMatch(category -> "API_KEY".equals(category.name())));
        assertFalse(java.util.Arrays.stream(TenantActivityTargetType.values())
                .anyMatch(targetType -> "API_KEY".equals(targetType.name())));
        String activityTypes = java.util.Arrays.stream(TenantActivityType.values())
                .map(Enum::name)
                .collect(java.util.stream.Collectors.joining(","));
        assertFalse(java.util.Arrays.stream(TenantActivityType.values())
                .anyMatch(type -> type.name().startsWith("API_KEY")));
        assertFalse(activityTypes.contains("INVITE_CREATED"));
    }

    @Test
    void recordSystemPlanActivityCoversWhitelistFilteringEventIdFallbackAndSizeLimit() {
        TenantMapper tenants = mock(TenantMapper.class);
        ActorSnapshotResolver actors = mock(ActorSnapshotResolver.class);
        ReliableDomainEventPublisher publisher = mock(ReliableDomainEventPublisher.class);
        DomainOutboxProperties props = new DomainOutboxProperties();
        props.setDetailsMaxBytes(256);
        TenantActivityRecorder recorder = new TenantActivityRecorder(tenants, actors, publisher, props);

        // 1. 非法入参及非系统白名单事件直接忽略
        recorder.recordSystemPlanActivity(null, "e1", TenantActivityType.TENANT_PLAN_DOWNGRADED, "T", null);
        recorder.recordSystemPlanActivity(10L, "e1", null, "T", null);
        recorder.recordSystemPlanActivity(10L, "e1", TenantActivityType.TENANT_PROFILE_UPDATED, "T", null);
        verifyNoInteractions(publisher);

        // 2. 携带 eventId 与混合详情（含白名单、非白名单、null key/value）仅保留允许字段
        java.util.Map<String, Object> mixed = new java.util.LinkedHashMap<>();
        mixed.put("oldPlan", "STANDARD");
        mixed.put("newPlan", "FREE");
        mixed.put("secretKey", "drop-me");
        mixed.put("reason", null);
        mixed.put(null, "drop-null-key");
        recorder.recordSystemPlanActivity(10L, "  evt-down-1  ",
                TenantActivityType.TENANT_PLAN_DOWNGRADED, "TeamAlpha", mixed);

        ArgumentCaptor<com.yonagi.verse.common.async.api.DomainEvent> cap =
                ArgumentCaptor.forClass(com.yonagi.verse.common.async.api.DomainEvent.class);
        verify(publisher).publish(cap.capture(), eq(10L));
        TenantActivityEvent ev1 = (TenantActivityEvent) cap.getValue();
        assertEquals("evt-down-1", ev1.getEventId());
        assertEquals("evt-down-1", ev1.getKey());
        assertEquals("SYSTEM", ev1.getActorType());
        assertNull(ev1.getActorUserId());
        assertEquals("TeamAlpha", ev1.getTargetName());
        assertEquals(2, ev1.getDetails().size());
        assertEquals("STANDARD", ev1.getDetails().get("oldPlan"));
        assertEquals("FREE", ev1.getDetails().get("newPlan"));

        // 3. 空白 eventId / null tenantName / null details 走兜底逻辑
        recorder.recordSystemPlanActivity(11L, "   ", TenantActivityType.TENANT_AUTO_RENEW_ENABLED, null, null);
        recorder.recordSystemPlanActivity(12L, null, TenantActivityType.TENANT_AUTO_RENEW_DISABLED, null, null);
        ArgumentCaptor<com.yonagi.verse.common.async.api.DomainEvent> cap2 =
                ArgumentCaptor.forClass(com.yonagi.verse.common.async.api.DomainEvent.class);
        verify(publisher).publish(cap2.capture(), eq(11L));
        TenantActivityEvent ev2 = (TenantActivityEvent) cap2.getValue();
        assertNotNull(ev2.getEventId());
        assertFalse(ev2.getEventId().isBlank());
        assertEquals("11", ev2.getKey());
        assertEquals("11", ev2.getTargetName());
        assertTrue(ev2.getDetails().isEmpty());

        // 4. 详情超出上限抛出 IllegalArgumentException
        java.util.Map<String, Object> huge = java.util.Map.of("reason", "x".repeat(400));
        assertThrows(IllegalArgumentException.class, () -> recorder.recordSystemPlanActivity(
                13L, "evt-huge", TenantActivityType.TENANT_PLAN_DOWNGRADED, "T", huge));
    }
}
