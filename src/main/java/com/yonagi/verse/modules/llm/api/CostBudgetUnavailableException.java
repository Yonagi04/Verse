package com.yonagi.verse.modules.llm.api;

import com.yonagi.verse.modules.apikey.api.CostBudgetErrorCodeEnum;
import com.yonagi.verse.common.convention.exception.ServerException;

public class CostBudgetUnavailableException extends ServerException {
    public CostBudgetUnavailableException() { super(CostBudgetErrorCodeEnum.UNAVAILABLE); }
}
