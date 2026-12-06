package com.yonagi.verse.modules.notification.infra.projection;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 通知分页列表筛选查询条件（供 MyBatis OGNL 动态 SQL 读取）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class NotificationListQuery {

    /** 通知类型过滤条件，可空。 */
    private String type;

    /** 严重级别过滤条件，可空。 */
    private String severity;

    /** 已读状态过滤条件（0/1），可空。 */
    private Integer isRead;
}
