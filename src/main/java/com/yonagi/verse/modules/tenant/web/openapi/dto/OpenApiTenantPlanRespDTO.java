package com.yonagi.verse.modules.tenant.web.openapi.dto;

import com.yonagi.verse.modules.tenant.web.dto.TenantPlanRespDTO;
import lombok.Data;

import java.util.List;

/**
 * OpenAPI 租户当前套餐与实时配额水位响应（裁剪前端升级弹窗目录与收银台开关字段）。
 */
@Data
public class OpenApiTenantPlanRespDTO {

    /** 租户业务 ID（字符串）。 */
    private String tenantId;

    /** 租户名称。 */
    private String tenantName;

    /** 租户类型：PERSONAL / TEAM。 */
    private String tenantType;

    /** 当前操作者在目标租户中的角色。 */
    private String role;

    /** 当前生效套餐等级：FREE / STANDARD / PREMIUM。 */
    private String planTier;

    /** 当前生效套餐中文展示名。 */
    private String planDisplayName;

    /** 套餐并发版本号（字符串）。 */
    private String planVersion;

    /** 套餐最近变更时间（上海时区 ISO-8601 字符串，可为 null）。 */
    private String planUpdatedAt;

    /** 套餐到期时间（上海时区 ISO-8601 字符串，可为 null）。 */
    private String planExpireAt;

    /** 自动续费扣款失败宽限截止时间（上海时区 ISO-8601 字符串，可为 null）。 */
    private String planGraceUntil;

    /** 是否已开启生效中的月付自动续费。 */
    private Boolean autoRenewActive;

    /** 当前生效的完整套餐权益上限。 */
    private TenantPlanRespDTO.EntitlementDTO entitlement;

    /** 当前租户实时资源用量水位。 */
    private TenantPlanRespDTO.UsageDTO usage;

    /** 降级后超出当前方案配额的软超限诊断清单。 */
    private List<TenantPlanRespDTO.SoftLockedItemDTO> softLockedItems;
}
