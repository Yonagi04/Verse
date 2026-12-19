package com.yonagi.verse.modules.tenant.web.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/07/26 18:43
 */
@Data
public class TenantSwitchRespDTO {

    /** 租户业务 ID。 */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long tenantId;

    /** 租户名称。 */
    private String name;

    /** 租户类型：PERSONAL / TEAM。 */
    private String type;

    /** 租户生效套餐等级：FREE / STANDARD / PREMIUM。 */
    private String planTier;

    /** 当前用户在目标租户中的角色。 */
    private String role;
}
