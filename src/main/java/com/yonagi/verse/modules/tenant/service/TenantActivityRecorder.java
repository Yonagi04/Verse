package com.yonagi.verse.modules.tenant.service;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.async.api.ReliableDomainEventPublisher;
import com.yonagi.verse.common.async.outbox.DomainOutboxProperties;
import com.yonagi.verse.modules.tenant.api.SystemActivitySnapshot;
import com.yonagi.verse.modules.tenant.api.TenantActivityCategory;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

/** 在业务事务内根据租户开关构建并可靠暂存动态事件。 */
@Component
@RequiredArgsConstructor
public class TenantActivityRecorder implements TenantActivityPort {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final TenantMapper tenantMapper;
    private final ActorSnapshotResolver actorResolver;
    private final ReliableDomainEventPublisher publisher;
    private final DomainOutboxProperties properties;

    /** 普通事件仅在当前事务观察到开关开启且当前套餐允许记录时写入。 */
    @Override
    public boolean record(Long tenantId, TenantActivityDraft draft) {
        TenantDO tenant = tenantMapper.selectOne(Wrappers.lambdaQuery(TenantDO.class)
                .select(TenantDO::getTenantId, TenantDO::getType, TenantDO::getPlanTier,
                        TenantDO::getActivityRecordingEnabled)
                .eq(TenantDO::getTenantId, tenantId).eq(TenantDO::getDelFlag, 0));
        if (tenant == null || !Integer.valueOf(1).equals(tenant.getActivityRecordingEnabled())) {
            return false;
        }
        if (!TenantPlanPolicy.resolve(tenant.getType(), tenant.getPlanTier()).activityRecordingEnabled()) {
            return false;
        }
        publish(tenantId, draft);
        return true;
    }

    /** 开启首事件和关闭末事件绕过更新后的开关过滤。 */
    @Override
    public void recordToggle(Long tenantId, TenantActivityDraft draft) { publish(tenantId, draft); }

    /** 已固化开关的系统事实，不读取当前用户或最新动态开关。 */
    @Override
    public void recordSystemSnapshot(SystemActivitySnapshot source) {
        if (!Boolean.TRUE.equals(source.activityEnabledSnapshot())) return;
        TenantActivityEvent event = new TenantActivityEvent();
        event.setEventId(source.activityEventId());
        event.setOccurredAt(source.triggeredAt().atZone(SHANGHAI).toInstant().toEpochMilli());
        event.setTenantId(source.tenantId());
        event.setKey(source.activityEventId());
        boolean tenant = "TENANT".equals(source.scopeType());
        event.setCategory(tenant ? TenantActivityCategory.TENANT : TenantActivityCategory.LLM_SERVICE);
        event.setActivityType(tenant ? TenantActivityType.TENANT_COST_LIMIT_REACHED : TenantActivityType.LLM_COST_LIMIT_REACHED);
        event.setActorType("SYSTEM");
        event.setActorUsername("system");
        event.setActorNickname("系统");
        event.setTargetType(tenant ? TenantActivityTargetType.TENANT : TenantActivityTargetType.LLM_SERVICE);
        event.setTargetId(String.valueOf(tenant ? source.tenantId() : source.serviceId()));
        event.setTargetName(tenant ? source.scopeName() : source.serviceName());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("period", source.periodType());
        details.put("periodStart", source.periodStart().atZone(SHANGHAI).toOffsetDateTime().toString());
        details.put("periodEnd", source.periodEnd().atZone(SHANGHAI).toOffsetDateTime().toString());
        details.put("triggeredAt", source.triggeredAt().atZone(SHANGHAI).toOffsetDateTime().toString());
        if (source.retryAt() != null) {
            details.put("retryAt", source.retryAt().atZone(SHANGHAI).toOffsetDateTime().toString());
        }
        event.setDetails(details);
        publisher.publish(event, source.tenantId());
    }

    @Override
    public void recordSystemPlanActivity(Long tenantId,
                                         String eventId,
                                         TenantActivityType type,
                                         String tenantName,
                                         Map<String, Object> details) {
        if (tenantId == null || type == null || !type.isAllowedSystemActivity()) {
            return;
        }
        TenantActivityEvent event = new TenantActivityEvent();
        if (eventId != null && !eventId.isBlank()) {
            event.setEventId(eventId.trim());
            event.setKey(eventId.trim());
        } else {
            event.setKey(String.valueOf(tenantId));
        }
        event.setTenantId(tenantId);
        event.setCategory(type.category());
        event.setActivityType(type);
        event.setActorType("SYSTEM");
        event.setActorUserId(null);
        event.setActorUsername("system");
        event.setActorNickname("系统");
        event.setTargetType(TenantActivityTargetType.TENANT);
        event.setTargetId(String.valueOf(tenantId));
        event.setTargetName(tenantName == null ? String.valueOf(tenantId) : tenantName);
        Map<String, Object> filtered = new LinkedHashMap<>();
        if (details != null) {
            for (Map.Entry<String, Object> entry : details.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null
                        && type.allowedDetailKeys().contains(entry.getKey())) {
                    filtered.put(entry.getKey(), entry.getValue());
                }
            }
        }
        event.setDetails(filtered);
        int bytes = JSON.toJSONString(filtered).getBytes(StandardCharsets.UTF_8).length;
        if (bytes > Math.max(256, properties.getDetailsMaxBytes())) {
            throw new IllegalArgumentException("动态详情超过安全大小上限");
        }
        publisher.publish(event, tenantId);
    }

    private void publish(Long tenantId, TenantActivityDraft draft) {
        ActorSnapshot actor = actorResolver.resolve(draft.actorUserId());
        TenantActivityEvent event = new TenantActivityEvent();
        event.setTenantId(tenantId);
        event.setKey(String.valueOf(tenantId));
        event.setCategory(draft.type().category());
        event.setActivityType(draft.type());
        event.setActorUserId(actor.userId());
        event.setActorUsername(actor.username());
        event.setActorNickname(actor.nickname());
        event.setTargetType(draft.targetType());
        event.setTargetId(draft.targetId());
        event.setTargetName(draft.targetName());
        event.setDetails(draft.details());
        int bytes = JSON.toJSONString(event.getDetails()).getBytes(StandardCharsets.UTF_8).length;
        if (bytes > Math.max(256, properties.getDetailsMaxBytes())) {
            throw new IllegalArgumentException("动态详情超过安全大小上限");
        }
        publisher.publish(event, tenantId);
    }
}
