package com.yonagi.verse.modules.identity.infra.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/09 18:35
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_login_history")
public class LoginHistoryDO {

    private Long id;

    private Long userId;

    private Date loginTime;

    private String deviceName;

    private String ip;

    private String region;

    private String result;

    private String failReason;

    /** 登录来源，旧事件默认密码 */
    private String loginSource;

    /**
     * 事件唯一 ID（幂等键）
     */
    private String eventId;
}
