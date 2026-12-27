package com.yonagi.verse.modules.budget.web.openapi.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.apikey.api.CostBudgetErrorCodeEnum;
import com.yonagi.verse.modules.apikey.api.CostLimitPatch;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;

import java.math.BigDecimal;

/**
 * OpenAPI 成本限额局部补丁（严格类型校验，禁止在此对象内嵌套 {@code expectedVersion}，版本号统一置于请求顶层）。
 */
@Getter
public class OpenApiCostLimitPatchDTO {

    /** 成本限额开关（省略表示保持原值）。 */
    private Boolean enabled;

    /** 日限额（正整数分字符串；显式 null 表示清空，省略表示保持）。 */
    private String dailyLimitFen;

    /** 周限额（正整数分字符串；显式 null 表示清空，省略表示保持）。 */
    private String weeklyLimitFen;

    /** 月限额（正整数分字符串；显式 null 表示清空，省略表示保持）。 */
    private String monthlyLimitFen;

    /** 日限额字段是否显式出现。 */
    @JsonIgnore
    private boolean dailyPresent;

    /** 周限额字段是否显式出现。 */
    @JsonIgnore
    private boolean weeklyPresent;

    /** 月限额字段是否显式出现。 */
    @JsonIgnore
    private boolean monthlyPresent;

    @JsonSetter
    public void setEnabled(JsonNode value) {
        if (value == null || !value.isBoolean()) {
            throw invalid();
        }
        this.enabled = value.booleanValue();
    }

    @JsonSetter
    public void setDailyLimitFen(JsonNode value) {
        this.dailyPresent = true;
        this.dailyLimitFen = parseAmount(value);
    }

    @JsonSetter
    public void setWeeklyLimitFen(JsonNode value) {
        this.weeklyPresent = true;
        this.weeklyLimitFen = parseAmount(value);
    }

    @JsonSetter
    public void setMonthlyLimitFen(JsonNode value) {
        this.monthlyPresent = true;
        this.monthlyLimitFen = parseAmount(value);
    }

    /** 明确拒绝在嵌套对象内重复传递 expectedVersion，避免与顶层版本字段产生歧义。 */
    @Schema(hidden = true)
    @JsonSetter("expectedVersion")
    public void rejectNestedExpectedVersion(JsonNode ignored) {
        throw invalid();
    }

    /** 转换为领域 {@link CostLimitPatch}。 */
    public CostLimitPatch toDomainPatch() {
        CostLimitPatch patch = new CostLimitPatch();
        JsonNodeFactory factory = JsonNodeFactory.instance;
        if (enabled != null) {
            patch.setEnabled(factory.booleanNode(enabled));
        }
        if (dailyPresent) {
            patch.setDailyLimitFen(dailyLimitFen == null ? factory.nullNode() : factory.textNode(dailyLimitFen));
        }
        if (weeklyPresent) {
            patch.setWeeklyLimitFen(weeklyLimitFen == null ? factory.nullNode() : factory.textNode(weeklyLimitFen));
        }
        if (monthlyPresent) {
            patch.setMonthlyLimitFen(monthlyLimitFen == null ? factory.nullNode() : factory.textNode(monthlyLimitFen));
        }
        return patch;
    }

    private String parseAmount(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual() || !value.textValue().matches("[0-9]{1,20}")) {
            throw invalid();
        }
        BigDecimal amount = new BigDecimal(value.textValue());
        if (amount.signum() <= 0 || amount.compareTo(CostLimitPatch.MAX_FEN) > 0) {
            throw invalid();
        }
        return amount.toPlainString();
    }

    private ClientException invalid() {
        return new ClientException(CostBudgetErrorCodeEnum.INVALID_CONFIG);
    }
}
