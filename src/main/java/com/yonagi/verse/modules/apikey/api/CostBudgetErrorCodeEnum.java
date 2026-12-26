package com.yonagi.verse.modules.apikey.api;

import com.yonagi.verse.common.convention.errorcode.IErrorCode;
import lombok.AllArgsConstructor;

/** 成本预算独立于模型故障及请求限流。 */
@AllArgsConstructor
public enum CostBudgetErrorCodeEnum implements IErrorCode {
    INVALID_CONFIG("A000604", "成本限额须为有效的正整数分，开启时至少配置一个周期"),
    VERSION_CONFLICT("A000605", "成本配置已更新，请刷新当前配置后重试"),
    NOT_READY("A000606", "成本数据尚未就绪或计费未开启，暂不能开启成本限额"),
    LLM_PRICE_REQUIRED("A000607", "请先配置模型价格"),
    LLM_PRICE_DISABLE_REQUIRES_BUDGET_OFF("A000608", "关闭模型价格前必须显式关闭成本限额"),
    WARNING_INVALID("A000609", "成本预警须有有效预算、50～99整数阈值和至少一个合法渠道"),
    SETTINGS_VERSION_CONFLICT("A000610", "租户设置已更新，请刷新后重试"),
    CONFIRMATION_INVALID("A000611", "确认凭证无效，请重新提交设置"),
    BUDGET_CONFIRMATION_REQUIRED("A000612", "开启或调整租户成本限额可能立即限制该租户全部模型调用，请显式传入 acknowledgeImmediateLimit=true 确认"),
    LIMIT_EXCEEDED("A000809", "此 API Key 的调用成本已达到限额"),
    UNAVAILABLE("B000802", "预算校验暂不可用，请稍后重试");

    private final String code;
    private final String message;
    public String code() { return code; }
    public String message() { return message; }
}
