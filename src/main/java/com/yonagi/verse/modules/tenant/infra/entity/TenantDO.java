package com.yonagi.verse.modules.tenant.infra.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yonagi.verse.common.persistence.BaseDO;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 租户实体
 *
 * @author Yonagi
 * @date 2026/07/11
 */
@Data
@TableName("t_tenant")
public class TenantDO extends BaseDO {

    /**
     * 自增主键
     */
    private Long id;

    /**
     * 租户唯一标识（业务ID）
     */
    private Long tenantId;

    /** 整份设置并发版本。 */
    private Long settingsVersion;

    /**
     * 租户名称
     */
    private String name;

    /**
     * 类型：PERSONAL / TEAM
     */
    private String type;

    /**
     * 租户套餐等级：FREE / STANDARD / PREMIUM
     */
    private String planTier;

    /**
     * 租户套餐并发版本号
     */
    private Long planVersion;

    /**
     * 租户套餐最近变更时间
     */
    private LocalDateTime planUpdatedAt;

    /**
     * 租户套餐到期时间（预留付费订阅）
     */
    private LocalDateTime planExpireAt;

    /**
     * 自动续费扣款失败宽限截止时间（上海时间，宽限期内禁止提前降级）
     */
    private LocalDateTime planGraceUntil;

    /**
     * 租户所有者用户ID，团队租户随超级管理员交接更新
     */
    private Long ownerId;

    /**
     * 租户描述
     */
    private String description;

    /**
     * 租户 Logo 在 S3 中的 objectKey
     */
    private String logo;

    /**
     * 租户头图在 S3 中的 objectKey
     */
    private String banner;

    /**
     * 加入审批模式：0=直接加入, 1=管理员审批；TODO 2=多级审批
     */
    private Integer joinApprovalMode;

    /**
     * 状态：0=停用, 1=正常
     */
    private Integer status;

    /**
     * 租户级 RPM 上限（NULL=不限）
     */
    private Integer rateLimitRpm;

    /**
     * 租户级 TPM 上限（NULL=不限）
     */
    private Integer rateLimitTpm;

    /**
     * 是否开启模型调用审计：0=关闭, 1=开启
     */
    private Integer auditEnabled;

    /**
     * 是否开启租户动态记录：0=关闭, 1=开启
     */
    private Integer activityRecordingEnabled;

    /**
     * 是否开启 Playground 功能：0=关闭, 1=开启
     */
    private Integer playgroundEnabled;
}
