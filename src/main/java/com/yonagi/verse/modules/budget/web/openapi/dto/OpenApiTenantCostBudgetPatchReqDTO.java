package com.yonagi.verse.modules.budget.web.openapi.dto;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.apikey.api.CostBudgetErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.CostWarningPatch;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;

/**
 * OpenAPI 租户级成本预算局部更新请求（PATCH + 单步显式确认语义）。
 */
@Getter
@Setter
public class OpenApiTenantCostBudgetPatchReqDTO {

    /** 顶层必填乐观锁配置版本号（防并发覆盖）。 */
    @NotBlank(message = "成本配置版本号不能为空")
    @Pattern(regexp = "0|[1-9][0-9]{0,18}", message = "成本配置版本号格式不正确")
    private String expectedVersion;

    /** 可选成本限额局部补丁（省略表示不变；与 costWarning 至少提供一项）。 */
    @Valid
    private OpenApiCostLimitPatchDTO costLimit;

    /** 可选成本预警局部补丁（省略表示不变；与 costLimit 至少提供一项）。 */
    @Valid
    private CostWarningPatch costWarning;

    /** 开启或调整租户限额金额时的单步显式确认标记（知晓达限后将立即限制全租户模型调用）。 */
    private Boolean acknowledgeImmediateLimit;

    @JsonSetter
    public void setCostLimit(OpenApiCostLimitPatchDTO value) {
        if (value == null) {
            throw new ClientException(CostBudgetErrorCodeEnum.INVALID_CONFIG);
        }
        this.costLimit = value;
    }

    @JsonSetter
    public void setCostWarning(CostWarningPatch value) {
        if (value == null) {
            throw new ClientException(CostBudgetErrorCodeEnum.WARNING_INVALID);
        }
        this.costWarning = value;
    }
}
