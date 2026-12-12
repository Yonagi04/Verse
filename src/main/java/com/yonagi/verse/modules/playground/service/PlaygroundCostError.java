package com.yonagi.verse.modules.playground.service;

import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.ErrorDataVO;
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO.Hit;
import com.yonagi.verse.modules.llm.api.CostBudgetDecision;
import com.yonagi.verse.modules.llm.api.CostLimitExceededException;

/** 与 SSE 和发流前 Result 共用的脱敏拒绝详情。 */
public final class PlaygroundCostError {
    private PlaygroundCostError() { }
    /** 仅返回命中范围、周期和可重试时间，不携带预算金额。 */
    public static ErrorDataVO data(CostLimitExceededException error, String requestId) {
        CostBudgetDecision status = error.getStatus();
        Hit primary = status.limits().getFirst();
        return new ErrorDataVO(primary.scope(), primary.period(), status.retryAt(), "Asia/Shanghai",
                status.limits(), requestId);
    }
}
