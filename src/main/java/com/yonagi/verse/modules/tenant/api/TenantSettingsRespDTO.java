package com.yonagi.verse.modules.tenant.api;

import lombok.Data;

/**
 * 租户设置快照响应。
 *
 * @author Yonagi
 */
@Data
public class TenantSettingsRespDTO {

    /** 租户业务 ID */
    private Long tenantId;

    /** 整份设置并发版本，字符串防止精度丢失。 */
    private String settingsVersion;

    /** 租户类型：PERSONAL / TEAM */
    private String type;

    /** 租户生效套餐等级：FREE / STANDARD / PREMIUM */
    private String planTier;

    /** 租户名称 */
    private String name;

    /** 租户简介 */
    private String description;

    /** 加入审批模式：0=直接加入，1=管理员审批 */
    private Integer joinApprovalMode;

    /** 是否开启模型调用审计（持久化配置值） */
    private Boolean auditEnabled;

    /** 模型调用审计当前是否实际生效（叠加套餐权益） */
    private Boolean effectiveAuditEnabled;

    /** 是否开启租户动态记录（持久化配置值） */
    private Boolean activityRecordingEnabled;

    /** 租户动态记录当前是否实际生效（叠加套餐权益） */
    private Boolean effectiveActivityRecordingEnabled;

    /** 是否开启 Playground 功能 */
    private Boolean playgroundEnabled;

    /** 租户级 RPM 上限，NULL 表示按套餐硬顶生效 */
    private Integer rateLimitRpm;

    /** 租户级 TPM 上限，NULL 表示按套餐硬顶生效 */
    private Integer rateLimitTpm;

    /** 当前套餐允许的租户 RPM 硬顶 */
    private Integer maxRpmCap;

    /** 当前套餐允许的租户 TPM 硬顶 */
    private Integer maxTpmCap;

    /** 当前用户在目标租户中的角色 */
    private String role;

    /** 当前用户是否可编辑设置 */
    private Boolean editable;
}
