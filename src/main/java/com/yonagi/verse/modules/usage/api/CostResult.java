package com.yonagi.verse.modules.usage.api;


import java.math.BigDecimal;

public record CostResult(CostStatus status, BigDecimal estimatedCostFen) {
    public static CostResult of(CostStatus status) {
        return new CostResult(status, null);
    }
}
