package com.yonagi.verse.modules.notification.api;


import java.util.List;

/**
 * 通知域对外唯一写入口，供业务域通过异步事件或受控事务同步创建站内通知。
 */
public interface NotificationDispatchPort {

    /** 事务提交后异步发布站内通知事件。 */
    void publishNotification(Long tenantId, String type, String severity,
                             String title, String content, Long senderId,
                             List<Long> recipientUserIds);

    /** 在当前事务内同步落库并在提交后推送（适用于评论通知、租户公告等强一致场景）。 */
    void createAndPush(Long tenantId, String type, String severity,
                       String title, String content, Long senderId,
                       List<Long> recipientUserIds);

    /** 幂等创建并推送告警类通知事件（已存在同 ID 通知时跳过重复写入）。 */
    void createAndPushIfAbsent(NotificationEvent event);
}
