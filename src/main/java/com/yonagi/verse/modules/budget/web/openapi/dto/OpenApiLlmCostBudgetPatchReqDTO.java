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
 * OpenAPI 模型级成本预算局部更新请求（PATCH 语义，支持仅更新预警配置）。
 */
@Getter
@Setter
public class OpenApiLlmCostBudgetPatchReqDTO {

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
