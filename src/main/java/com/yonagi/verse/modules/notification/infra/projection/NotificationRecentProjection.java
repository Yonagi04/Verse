package com.yonagi.verse.modules.notification.infra.projection;

import lombok.Data;
import lombok.experimental.Accessors;

import java.util.Date;

/**
 * 最近公告通知行投影。
 */
@Data
@Accessors(chain = true)
public class NotificationRecentProjection {

    /** 通知业务 ID。 */
    private Long notificationId;

    /** 通知标题。 */
    private String title;

    /** 通知正文。 */
    private String content;

    /** 通知严重级别。 */
    private String severity;

    /** 创建时间。 */
    private Date createTime;
}
