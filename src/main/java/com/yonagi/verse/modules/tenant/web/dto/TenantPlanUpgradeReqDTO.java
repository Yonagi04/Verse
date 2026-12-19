package com.yonagi.verse.modules.tenant.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * 租户方案升级请求 DTO。
 */
@Data
public class TenantPlanUpgradeReqDTO {

    /** 目标套餐等级：STANDARD / PREMIUM。 */
    @NotBlank(message = "目标方案不能为空")
    @Pattern(regexp = "STANDARD|PREMIUM", message = "目标方案仅支持 STANDARD 或 PREMIUM")
    private String targetPlan;

    /** 计费周期（用于审计与后续付费订阅兼容）：MONTHLY / YEARLY，默认 MONTHLY。 */
    @Pattern(regexp = "MONTHLY|YEARLY", message = "计费周期仅支持 MONTHLY 或 YEARLY")
    private String billingCycle;

    /** 租户套餐乐观并发版本号。 */
    @NotBlank(message = "方案版本号不能为空")
    private String expectedPlanVersion;
}
