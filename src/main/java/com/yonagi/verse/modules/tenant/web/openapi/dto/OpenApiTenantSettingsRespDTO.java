package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.Data;

/**
 * OpenAPI 租户设置快照响应（tenantId 统一为字符串）。
 */
@Data
public class OpenApiTenantSettingsRespDTO {

    /** 租户业务 ID（字符串）。 */
    private String tenantId;

    /** 设置并发版本号（字符串）。 */
    private String settingsVersion;

    /** 租户类型：PERSONAL / TEAM。 */
    private String type;

    /** 租户生效套餐等级：FREE / STANDARD / PREMIUM。 */
    private String planTier;

    /** 租户名称。 */
    private String name;

    /** 租户简介（可为 null）。 */
    private String description;

    /** 加入审批模式：0=直接加入，1=管理员审批。 */
    private Integer joinApprovalMode;

    /** 模型调用审计开关配置值。 */
    private Boolean auditEnabled;

    /** 模型调用审计当前实际生效状态（叠加套餐权益）。 */
    private Boolean effectiveAuditEnabled;

    /** 租户动态记录开关配置值。 */
    private Boolean activityRecordingEnabled;

    /** 租户动态记录当前实际生效状态（叠加套餐权益）。 */
    private Boolean effectiveActivityRecordingEnabled;

    /** Playground 功能开关。 */
    private Boolean playgroundEnabled;

    /** 租户级 RPM 上限（null 表示按套餐硬顶生效）。 */
    private Integer rateLimitRpm;

    /** 租户级 TPM 上限（null 表示按套餐硬顶生效）。 */
    private Integer rateLimitTpm;

    /** 当前套餐允许的 RPM 硬顶。 */
    private Integer maxRpmCap;

    /** 当前套餐允许的 TPM 硬顶。 */
    private Integer maxTpmCap;

    /** 当前操作者在目标租户中的角色。 */
    private String role;

    /** 当前操作者是否具备修改设置权限。 */
    private Boolean editable;
}
