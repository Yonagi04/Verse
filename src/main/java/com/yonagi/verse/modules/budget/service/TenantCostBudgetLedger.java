package com.yonagi.verse.modules.budget.service;
import com.yonagi.verse.modules.budget.infra.entity.CostBudgetPeriodDO;
import com.yonagi.verse.modules.budget.infra.entity.CostBudgetSettlementDO;
import com.yonagi.verse.modules.budget.infra.entity.TenantCostBudgetDO;
import com.yonagi.verse.modules.budget.infra.mapper.CostBudgetInvocationMapper;
import com.yonagi.verse.modules.budget.infra.mapper.CostBudgetPeriodMapper;
import com.yonagi.verse.modules.budget.infra.mapper.CostBudgetSettlementMapper;
import com.yonagi.verse.modules.budget.infra.mapper.TenantCostBudgetMapper;
import com.yonagi.verse.modules.budget.web.dto.LlmCostStatusRespDTO;
import com.yonagi.verse.modules.budget.web.dto.TenantCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.api.CostLimitConfig;
import com.yonagi.verse.modules.llm.api.CostBudgetDecision;
import com.yonagi.verse.modules.llm.api.CostBudgetUnavailableException;
import com.yonagi.verse.common.util.BudgetPeriodResolver;

import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.modules.usage.api.UsageOutboxProperties;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.tenant.api.TenantBudgetInitializer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** 调用者先锁租户配置；费用与准入共用主库真相，不缓存。 */
@Service
public class TenantCostBudgetLedger implements TenantBudgetInitializer {
    private final TenantCostBudgetMapper budgets;
    private final CostBudgetSettlementMapper settlements;
    private final CostBudgetInvocationMapper invocations;
    private final CostBudgetPeriodMapper periods;
    private final BudgetExecutionRegistry registry;
    private final BudgetPeriodResolver time;
    private final UsageOutboxProperties outbox;
    private final LlmCostAlertCaptureService alerts;
    @Value("${verse.llm.costing.enabled:true}") private boolean costingEnabled;
    private CostReconciliationBudgetRead reconciledBudgets;
    private final TenantPlanBudgetPolicy planPolicy;

    @Autowired
    public TenantCostBudgetLedger(TenantCostBudgetMapper budgets,
                                  CostBudgetSettlementMapper settlements,
                                  CostBudgetInvocationMapper invocations,
                                  CostBudgetPeriodMapper periods,
                                  BudgetExecutionRegistry registry,
                                  BudgetPeriodResolver time,
                                  UsageOutboxProperties outbox,
                                  LlmCostAlertCaptureService alerts,
                                  TenantPlanBudgetPolicy planPolicy) {
        this(budgets, settlements, invocations, periods, registry, time, outbox, alerts,
                Objects.requireNonNull(planPolicy, "planPolicy"), true);
    }

    /** 兼容既有八参单测构造器（生产环境由 Spring 调用 @Autowired 全参构造器强制注入）。 */
    public TenantCostBudgetLedger(TenantCostBudgetMapper budgets,
                                  CostBudgetSettlementMapper settlements,
                                  CostBudgetInvocationMapper invocations,
                                  CostBudgetPeriodMapper periods,
                                  BudgetExecutionRegistry registry,
                                  BudgetPeriodResolver time,
                                  UsageOutboxProperties outbox,
                                  LlmCostAlertCaptureService alerts) {
        this(budgets, settlements, invocations, periods, registry, time, outbox, alerts, null, false);
    }

    private TenantCostBudgetLedger(TenantCostBudgetMapper budgets,
                                   CostBudgetSettlementMapper settlements,
                                   CostBudgetInvocationMapper invocations,
                                   CostBudgetPeriodMapper periods,
                                   BudgetExecutionRegistry registry,
                                   BudgetPeriodResolver time,
                                   UsageOutboxProperties outbox,
                                   LlmCostAlertCaptureService alerts,
                                   TenantPlanBudgetPolicy planPolicy,
                                   boolean ignored) {
        this.budgets = budgets;
        this.settlements = settlements;
        this.invocations = invocations;
        this.periods = periods;
        this.registry = registry;
        this.time = time;
        this.outbox = outbox;
        this.alerts = alerts;
        this.planPolicy = planPolicy;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReconciledBudgets(CostReconciliationBudgetRead read) {
        this.reconciledBudgets = read;
    }

    public TenantCostBudgetDO lock(Long tenantId) {
        var row = budgets.lock(tenantId);
        if (row == null) throw new CostBudgetUnavailableException();
        return row;
    }
    @Override
    public void createBudgetLedger(Long tenantId) {
        create(tenantId);
    }

    public void create(Long tenantId) {
        var row = new TenantCostBudgetDO(); row.setId(SnowflakeIdUtil.nextId()); row.setTenantId(tenantId);
        row.setCostLimitEnabled(false); row.setWarningEnabled(false); row.setWarningThresholdPercent(80);
        row.setWarningChannels("[]"); row.setConfigVersion(0L); row.setCreateTime(time.local(time.now()));
        row.setUpdateTime(row.getCreateTime()); budgets.insert(row);
    }
    public boolean ready(TenantCostBudgetDO config, Instant now) {
        if (!costingEnabled || !outbox.isEnabled() || config.getCostDataReason() != null) return false;
        if (reconciledBudgets != null && reconciledBudgets.enabled()) {
            return true;
        }
        var pending = invocations.tenantUnfinished(config.getTenantId(), time.earliest(now));
        return pending.size() <= 1000 && pending.stream().allMatch(row -> "RUNNING".equals(row.getState()))
                && registry.confirmed(pending).size() == pending.size();
    }
    public CostBudgetDecision decision(TenantCostBudgetDO config) {
        if (!effectiveEnabled(config)) return new CostBudgetDecision(List.of(), false);
        var state = snapshot(config, null);
        return new CostBudgetDecision(state.limits(), "UNKNOWN".equals(state.budgetState()));
    }
    /** 确认预览只读费用事实，不重建 period、不触发写入。 */
    public CostBudgetDecision preview(TenantCostBudgetDO config) {
        if (!effectiveEnabled(config)) return new CostBudgetDecision(List.of(), false);
        var now = time.now();
        if (!ready(config, now)) return new CostBudgetDecision(List.of(), true);
        var staged = stagedCosts(config.getTenantId(), now);
        if (!staged.available()) return new CostBudgetDecision(List.of(), true);
        List<ApiKeyCostStatusRespDTO.Hit> hits = new ArrayList<>();
        for (var p : time.resolve(now)) {
            var row = staged.include(aggregate(config, p), p, null, null);
            var limit = effectiveLimit(config, p.type());
            if (limit != null && row.getUsedCostFen().compareTo(limit) >= 0)
                hits.add(new ApiKeyCostStatusRespDTO.Hit("TENANT", p.type(), time.iso(p.end())));
        }
        return new CostBudgetDecision(hits, false);
    }
    public TenantCostStatusRespDTO.Full snapshot(TenantCostBudgetDO config, String settingsVersion) {
        var now = time.now();
        boolean ready = ready(config, now);
        var staged = ready ? stagedCosts(config.getTenantId(), now) : CostReconciliationBudgetRead.StagedCosts.EMPTY;
        boolean available = ready && staged.available(), enabled = effectiveEnabled(config);
        List<ApiKeyCostStatusRespDTO.PeriodStatus> details = new ArrayList<>();
        List<ApiKeyCostStatusRespDTO.Hit> hits = new ArrayList<>();
        for (var p : time.resolve(now)) {
            var configuredLimit = limit(config, p.type());
            var effectiveLimit = effectiveLimit(config, p.type());
            var row = available ? staged.include(load(config, p), p, null, null) : null;
            Boolean exceeded = row == null ? null : effectiveLimit != null && row.getUsedCostFen().compareTo(effectiveLimit) >= 0;
            boolean effective = enabled && Boolean.TRUE.equals(exceeded);
            if (effective) hits.add(new ApiKeyCostStatusRespDTO.Hit("TENANT", p.type(), time.iso(p.end())));
            details.add(new ApiKeyCostStatusRespDTO.PeriodStatus(p.type(), time.iso(p.start()), time.iso(p.end()), amount(configuredLimit),
                    row == null ? null : amount(row.getUsedCostFen()), row == null || configuredLimit == null ? null : amount(configuredLimit.subtract(row.getUsedCostFen()).max(BigDecimal.ZERO)),
                    exceeded, effective, row == null ? null : String.valueOf(row.getCalculatedCount()), row == null ? null : String.valueOf(row.getUnpricedCount()),
                    row == null ? null : String.valueOf(row.getUncalculableCount()), row == null ? null : String.valueOf(row.getNotChargeableCount())));
        }
        var decision = new CostBudgetDecision(hits, enabled && !available);
        return new TenantCostStatusRespDTO.Full(String.valueOf(config.getTenantId()), "FULL", settingsVersion, config(config), warning(config),
                "CNY", "Asia/Shanghai", List.of("API_KEY", "PLAYGROUND"), time.iso(time.local(now)), available ? "READY" : "UNAVAILABLE",
                !enabled ? "DISABLED" : !available ? "UNKNOWN" : hits.isEmpty() ? "AVAILABLE" : "LIMITED",
                decision.retryAt(), details, decision.limits(),
                reconciledBudgets != null && reconciledBudgets.enabled()
                        && (planPolicy == null || planPolicy.isReconciliationEnabled(config.getTenantId()))
                        ? reconciledBudgets.summary(config.getTenantId(), now) : null);
    }

    /** 结合租户当前套餐判断租户级成本拦截是否实际生效。 */
    public boolean effectiveEnabled(TenantCostBudgetDO config) {
        return planPolicy == null
                ? Boolean.TRUE.equals(config.getCostLimitEnabled())
                : planPolicy.isTenantBudgetEffective(config);
    }

    /** 结合租户当前套餐裁剪允许生效的周期限额。 */
    public BigDecimal effectiveLimit(TenantCostBudgetDO config, String periodType) {
        return planPolicy == null
                ? limit(config, periodType)
                : planPolicy.effectiveTenantLimit(config, periodType);
    }
    public CostBudgetPeriodDO load(TenantCostBudgetDO config, BudgetPeriodResolver.Period period) {
        var row = periods.lockScope(config.getTenantId(), "TENANT", config.getTenantId(), period.type(), period.start());
        if (row != null) return row;
        row = aggregate(config, period); periods.insert(row); return row;
    }
    private CostBudgetPeriodDO aggregate(TenantCostBudgetDO config, BudgetPeriodResolver.Period period) {
        var row = new CostBudgetPeriodDO(); row.setId(SnowflakeIdUtil.nextId()); row.setTenantId(config.getTenantId());
        row.setScopeType("TENANT"); row.setScopeId(config.getTenantId()); row.setPeriodType(period.type());
        row.setPeriodStart(period.start()); row.setPeriodEnd(period.end());
        row.setRebuildVersion(0L); row.setUpdateTime(time.local(time.now()));
        if (reconciledBudgets != null && reconciledBudgets.enabled()) {
            reconciledBudgets.rebuild(row, null, null);
        } else {
            CostReconciliationBudgetRead.populate(row, settlements.aggregateTenant(config.getTenantId(), period.start(), period.end()));
        }
        return row;
    }
    public void apply(TenantCostBudgetDO config, CostBudgetSettlementDO fact) {
        for (var p : time.resolve(fact.getRequestStartedAt().atZone(BudgetPeriodResolver.ZONE).toInstant())) {
            var row = load(config, p); CostBudgetService.add(row, fact); row.setUpdateTime(time.local(time.now())); periods.updateById(row);
        }
    }
    public void capture(TenantCostBudgetDO config) {
        var now = time.now();
        if (!effectiveEnabled(config) || !ready(config, now)) {
            return;
        }
        capture(config, now, stagedCosts(config.getTenantId(), now));
    }

    void capture(TenantCostBudgetDO config, Instant now, CostReconciliationBudgetRead.StagedCosts staged) {
        if (staged.available()) {
            alerts.capture(config, time.resolve(now).stream().map(p -> staged.include(load(config, p), p, null, null)).toList());
        }
    }

    CostReconciliationBudgetRead.StagedCosts stagedCosts(Long tenantId, Instant now) {
        return CostReconciliationBudgetRead.stagedWhenEnabled(reconciledBudgets, tenantId, now);
    }
    public void unavailable(TenantCostBudgetDO config, String reason) {
        config.setCostDataReason(reason); budgets.updateById(config);
    }
    public static BigDecimal limit(TenantCostBudgetDO row, String period) {
        return switch (period) { case "DAY" -> row.getDailyLimitFen(); case "WEEK" -> row.getWeeklyLimitFen(); default -> row.getMonthlyLimitFen(); };
    }
    public static CostLimitConfig config(TenantCostBudgetDO row) {
        return new CostLimitConfig(Boolean.TRUE.equals(row.getCostLimitEnabled()), amount(row.getDailyLimitFen()), amount(row.getWeeklyLimitFen()),
                amount(row.getMonthlyLimitFen()), String.valueOf(row.getConfigVersion()));
    }
    public static List<String> channels(TenantCostBudgetDO row) { return JSON.parseArray(row.getWarningChannels(), String.class); }
    public static LlmCostStatusRespDTO.Warning warning(TenantCostBudgetDO row) {
        return new LlmCostStatusRespDTO.Warning(Boolean.TRUE.equals(row.getWarningEnabled()), Boolean.TRUE.equals(row.getCostLimitEnabled())
                && Boolean.TRUE.equals(row.getWarningEnabled()), row.getWarningThresholdPercent(), channels(row));
    }
    private static String amount(BigDecimal value) { return LlmCostBudgetLedger.amount(value); }
}
