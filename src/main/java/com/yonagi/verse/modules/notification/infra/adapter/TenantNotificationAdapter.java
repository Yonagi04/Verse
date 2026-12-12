package com.yonagi.verse.modules.notification.infra.adapter;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.notification.infra.entity.NotificationDO;
import com.yonagi.verse.modules.notification.infra.mapper.NotificationMapper;
import com.yonagi.verse.modules.notification.service.NotificationService;
import com.yonagi.verse.modules.tenant.api.TenantNotificationPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;

/**
 * 通知域对租户通知端口的适配实现，保持异步事件投递与同步公告发送的原有语义。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TenantNotificationAdapter implements TenantNotificationPort {

    private final NotificationService notificationService;
    private final NotificationMapper notificationMapper;

    @Override
    public void publishNotification(Long tenantId, String type, String severity,
                                    String title, String content, Long senderId,
                                    List<Long> recipientUserIds) {
        notificationService.publishNotification(tenantId, type, severity, title, content, senderId, recipientUserIds);
    }

    @Override
    public void sendAnnouncementSync(Long tenantId, String severity, String title, String content,
                                     Long senderId, List<Long> recipientUserIds, int maxPerDay) {
        LambdaQueryWrapper<NotificationDO> queryWrapper = Wrappers.lambdaQuery(NotificationDO.class)
                .eq(NotificationDO::getTenantId, tenantId)
                .eq(NotificationDO::getType, "ANNOUNCEMENT")
                .isNotNull(NotificationDO::getSenderId)
                .ge(NotificationDO::getCreateTime, startOfToday());
        Long count = notificationMapper.selectCount(queryWrapper);
        if (count >= maxPerDay) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOTIFICATION_SEND_PER_DAY_LIMIT);
        }
        try {
            notificationService.createAndPush(tenantId, "ANNOUNCEMENT", severity,
                    title, content, senderId, recipientUserIds);
        } catch (Exception e) {
            log.error("Sending notification in tenant error: tenant {}", tenantId, e);
            throw new ServerException(null, e, TenantErrorCodeEnum.TENANT_NOTIFICATION_PUSH_ERROR);
        }
    }

    private Date startOfToday() {
        return Date.from(LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant());
    }
}
