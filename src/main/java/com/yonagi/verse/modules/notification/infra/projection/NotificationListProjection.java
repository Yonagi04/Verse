package com.yonagi.verse.modules.notification.infra.projection;

import lombok.Data;
import lombok.experimental.Accessors;

import java.util.Date;

/**
 * 通知分页列表行投影。
 */
@Data
@Accessors(chain = true)
public class NotificationListProjection {

    /** 通知业务 ID。 */
    private Long notificationId;

    /** 通知标题。 */
    private String title;

    /** 通知正文。 */
    private String content;

    /** 通知类型。 */
    private String type;

    /** 通知严重级别。 */
    private String severity;

    /** 是否已读。 */
    private Boolean isRead;

    /** 创建时间。 */
    private Date createTime;
}
