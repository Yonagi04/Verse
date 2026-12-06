package com.yonagi.verse.modules.usage.service;

import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.usage.api.UsageOutboxStagerPort;
import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.api.UsageOutboxProperties;
import com.yonagi.verse.modules.usage.infra.entity.TokenUsageOutboxDO;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageOutboxMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;

/** 强制加入结算事务，避免报表事件已提交而预算回滚。 */
@Component
@RequiredArgsConstructor
public class UsageOutboxStager implements UsageOutboxStagerPort {
    private final TokenUsageOutboxMapper mapper;
    private final UsageOutboxProperties properties;
    private final UserDirectoryPort users;

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void stage(TokenUsageEvent event, String payload, LocalDateTime now) {
        if (!properties.isEnabled()) throw new IllegalStateException("usage outbox disabled");
        if (event == null || event.getUserId() == null) throw new IllegalArgumentException("用量事件缺少用户");
        var owner = users.lockResourceOwner(event.getUserId()).orElse(null);
        if (owner == null) throw new IllegalStateException("用量用户不存在");
        // 在途预算仍完成结算，已注销用户的统计载荷不再进入 Outbox。
        if (Integer.valueOf(2).equals(owner.status()) || !Integer.valueOf(0).equals(owner.delFlag())) return;
        TokenUsageOutboxDO existing = mapper.selectOne(Wrappers.lambdaQuery(TokenUsageOutboxDO.class)
                .eq(TokenUsageOutboxDO::getEventId, event.getEventId()).last("FOR UPDATE"));
        if (existing != null) {
            if (!JSON.parseObject(existing.getPayloadJson()).equals(JSON.parseObject(payload))) {
                throw new IllegalStateException("outbox snapshot conflict");
            }
            return;
        }
        TokenUsageOutboxDO row = new TokenUsageOutboxDO();
        row.setEventId(event.getEventId()); row.setTenantId(event.getTenantId());
        row.setUserId(event.getUserId());
        row.setEventType(event.eventType()); row.setMessageKey(event.getKey()); row.setPayloadJson(payload);
        row.setStatus("PENDING"); row.setAttemptCount(0); row.setNextRetryAt(now);
        row.setCreateTime(now); row.setUpdateTime(now);
        mapper.insert(row);
    }
}
