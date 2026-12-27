package com.yonagi.verse.modules.budget.service;

import com.yonagi.verse.common.util.BudgetPeriodResolver;
import com.yonagi.verse.modules.budget.infra.entity.CostBudgetPeriodDO;
import com.yonagi.verse.modules.budget.infra.entity.CostBudgetSettlementDO;
import com.yonagi.verse.modules.budget.infra.entity.LlmCostBudgetDO;
import com.yonagi.verse.modules.budget.infra.mapper.CostBudgetPeriodMapper;
import com.yonagi.verse.modules.budget.infra.mapper.CostBudgetSettlementMapper;
import com.yonagi.verse.modules.budget.infra.mapper.LlmCostBudgetMapper;
import com.yonagi.verse.modules.usage.api.UsageOutboxProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LlmCostBudgetRoutingHintTest {

    private LlmCostBudgetMapper budgetMapper;
    private CostBudgetPeriodMapper periodMapper;
    private CostReconciliationBudgetRead reconciledBudgets;
    private BudgetPeriodResolver time;
    private LlmCostBudgetLedger ledger;

    @BeforeEach
    void setUp() {
        budgetMapper = mock(LlmCostBudgetMapper.class);
        periodMapper = mock(CostBudgetPeriodMapper.class);
        reconciledBudgets = mock(CostReconciliationBudgetRead.class);
        UsageOutboxProperties outboxProps = new UsageOutboxProperties();
        outboxProps.setEnabled(true);
        time = new BudgetPeriodResolver(Clock.fixed(Instant.parse("2026-12-27T04:00:00Z"), BudgetPeriodResolver.ZONE));
        ledger = new LlmCostBudgetLedger(
                budgetMapper,
                mock(CostBudgetSettlementMapper.class),
                periodMapper,
                mock(BudgetExecutionRegistry.class),
                time,
                outboxProps,
                mock(LlmCostAlertCaptureService.class));
        ReflectionTestUtils.setField(ledger, "costingEnabled", true);
        ledger.setReconciledBudgets(reconciledBudgets);
    }

    @Test
    void shortCircuitsImmediatelyWhenNoCandidateHasModelBudgetEnabled() {
        when(budgetMapper.selectList(any())).thenReturn(List.of());
        Set<Long> blocked = ledger.findKnownUnavailableOrExhaustedModelIds(10L, List.of(101L, 102L));
        assertTrue(blocked.isEmpty());
        verifyNoInteractions(periodMapper);
        verifyNoInteractions(reconciledBudgets);
    }

    @Test
    void detectsCostDataReasonExhaustedPeriodPlusStagedAndUnavailableStaged() {
        LlmCostBudgetDO broken = config(101L, "100", "SNAPSHOT_CONFLICT");
        LlmCostBudgetDO exhaustedWithStaged = config(102L, "100", null);
        LlmCostBudgetDO healthy = config(103L, "500", null);
        when(budgetMapper.selectList(any())).thenReturn(List.of(broken, exhaustedWithStaged, healthy));

        BudgetPeriodResolver.Period day = time.resolve(time.now()).stream()
                .filter(p -> "DAY".equals(p.type())).findFirst().orElseThrow();

        CostBudgetPeriodDO p102 = new CostBudgetPeriodDO();
        p102.setScopeId(102L);
        p102.setPeriodType("DAY");
        p102.setPeriodStart(day.start());
        p102.setPeriodEnd(day.end());
        p102.setUsedCostFen(new BigDecimal("70"));
        p102.setCalculatedCount(1L);

        CostBudgetSettlementDO stagedRow = new CostBudgetSettlementDO();
        stagedRow.setServiceId(102L);
        stagedRow.setEstimatedCostFen(new BigDecimal("35"));
        stagedRow.setRequestStartedAt(LocalDateTime.ofInstant(time.now(), BudgetPeriodResolver.ZONE));

        when(reconciledBudgets.enabled()).thenReturn(true);
        when(reconciledBudgets.staged(10L, time.now()))
                .thenReturn(new CostReconciliationBudgetRead.StagedCosts(true, List.of(stagedRow)));
        when(periodMapper.selectList(any())).thenReturn(List.of(p102));

        Set<Long> blocked = ledger.findKnownUnavailableOrExhaustedModelIds(10L, List.of(101L, 102L, 103L));
        assertEquals(Set.of(101L, 102L), blocked);

        // 对账暂存不可用时，所有开启模型成本限制的服务均标记为不可用
        when(reconciledBudgets.staged(10L, time.now()))
                .thenReturn(CostReconciliationBudgetRead.StagedCosts.UNAVAILABLE);
        Set<Long> allBlocked = ledger.findKnownUnavailableOrExhaustedModelIds(10L, List.of(101L, 102L, 103L));
        assertEquals(Set.of(101L, 102L, 103L), allBlocked);
    }

    private LlmCostBudgetDO config(Long serviceId, String dailyLimitFen, String reason) {
        LlmCostBudgetDO cfg = new LlmCostBudgetDO();
        cfg.setTenantId(10L);
        cfg.setServiceId(serviceId);
        cfg.setCostLimitEnabled(true);
        cfg.setDailyLimitFen(new BigDecimal(dailyLimitFen));
        cfg.setCostDataReason(reason);
        return cfg;
    }
}
