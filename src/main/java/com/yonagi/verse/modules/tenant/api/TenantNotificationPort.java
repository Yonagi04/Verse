package com.yonagi.verse.modules.tenant.api;

import java.util.List;

/**
 * 租户域通知发送端口，由通知域实现，显式区分异步事件通知与同步公告推送。
 */
public interface TenantNotificationPort {

    /** 事务提交后异步发送租户系统通知（成员变更、审批结果、租户停用）。 */
    void publishNotification(Long tenantId, String type, String severity,
                             String title, String content, Long senderId,
                             List<Long> recipientUserIds);

    /**
     * 同步发送租户公告（含当日发送次数校验及同步落库推送，失败直接抛出租户公告异常）。
     */
    void sendAnnouncementSync(Long tenantId, String severity, String title, String content,
                              Long senderId, List<Long> recipientUserIds, int maxPerDay);
}
