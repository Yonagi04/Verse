package com.yonagi.verse.modules.budget.service;
import com.yonagi.verse.modules.budget.infra.entity.CostBudgetInvocationDO;
import com.yonagi.verse.modules.budget.infra.entity.CostBudgetPeriodDO;
import com.yonagi.verse.modules.budget.infra.entity.CostBudgetSettlementDO;
import com.yonagi.verse.modules.budget.infra.entity.LlmCostBudgetDO;
import com.yonagi.verse.modules.budget.infra.entity.TenantCostBudgetDO;
import com.yonagi.verse.modules.budget.infra.mapper.CostBudgetInvocationMapper;
import com.yonagi.verse.modules.budget.infra.mapper.CostBudgetPeriodMapper;
import com.yonagi.verse.modules.budget.infra.mapper.CostBudgetSettlementMapper;
import com.yonagi.verse.modules.apikey.api.CostBudgetErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.usage.api.CostStatus;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.apikey.api.ApiKeyBudgetState;
import com.yonagi.verse.modules.apikey.api.ApiKeyBudgetStorePort;
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.api.ApiKeyErrorCodeEnum;
import com.yonagi.verse.modules.apikey.api.CostLimitConfig;
import com.yonagi.verse.modules.llm.api.BudgetInvocationMode;
import com.yonagi.verse.modules.llm.api.UpstreamCompletionProof;
import com.yonagi.verse.modules.llm.api.CostBudgetDecision;
import com.yonagi.verse.modules.llm.api.CostLimitExceededException;
import com.yonagi.verse.modules.llm.api.CostBudgetUnavailableException;
import com.yonagi.verse.common.util.BudgetPeriodResolver;

import cn.hutool.crypto.digest.DigestUtil;
import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.llm.api.UpstreamAttemptControl;
import com.yonagi.verse.modules.usage.api.UsageOutboxStagerPort;
import com.yonagi.verse.modules.usage.api.UsageOutboxProperties;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.enums.*;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.apikey.api.CostLimitPatch;
import com.yonagi.verse.modules.apikey.api.ApiKeyBudgetPort;
import com.yonagi.verse.modules.llm.api.InvocationBudgetPort;
import com.yonagi.verse.modules.usage.api.UsageEventIdResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** 主库预算真相来源；每个事务只持有短行锁，不等待上游调用。 */
@Slf4j
@Service
public class CostBudgetService implements ApiKeyBudgetPort, UsageEventIdResolver, InvocationBudgetPort {
    private final LlmCostBudgetLedger llmBudgets;
    private final TenantCostBudgetLedger tenantBudgets;
    private final UserDirectoryPort users;
    private io.micrometer.core.instrument.MeterRegistry metrics;
    @org.springframework.beans.factory.annotation.Autowired
    public void setMetrics(io.micrometer.core.instrument.MeterRegistry registry) { this.metrics = registry; }
    private CostReconciliationTracking reconciliation;
    private CostReconciliationBudgetRead reconciledBudgets;
    private final TenantPlanBudgetPolicy planPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReconciliationTracking(CostReconciliationTracking tracking) {
        this.reconciliation = tracking;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReconciledBudgets(CostReconciliationBudgetRead read) {
        this.reconciledBudgets = read;
    }
    private final ApiKeyBudgetStorePort keys;
    private final CostBudgetInvocationMapper invocations;
    private final CostBudgetSettlementMapper settlements;
    private final CostBudgetPeriodMapper periods;
    private final BudgetPeriodResolver time;
    private final BudgetExecutionRegistry registry;
    private final UsageOutboxStagerPort outbox;
    private final UsageOutboxProperties outboxProperties;
    private final TransactionTemplate transaction;
    private final Set<String> untrackedRequests = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Map<String, PendingSettlement> pendingSnapshots = new java.util.concurrent.ConcurrentHashMap<>();

    private record PendingSettlement(TokenUsageEvent event, UpstreamCompletionProof proof) { }
    @Value("${verse.llm.costing.enabled:true}") private boolean costingEnabled;

    @org.springframework.beans.factory.annotation.Autowired
    public CostBudgetService(ApiKeyBudgetStorePort keys, CostBudgetInvocationMapper invocations,
            CostBudgetSettlementMapper settlements, CostBudgetPeriodMapper periods,
            BudgetPeriodResolver time, BudgetExecutionRegistry registry, UsageOutboxStagerPort outbox,
            UsageOutboxProperties outboxProperties, PlatformTransactionManager manager, LlmCostBudgetLedger llmBudgets,
            TenantCostBudgetLedger tenantBudgets, UserDirectoryPort users, TenantPlanBudgetPolicy planPolicy) {
        this(keys, invocations, settlements, periods, time, registry, outbox, outboxProperties, manager,
                llmBudgets, tenantBudgets, users, Objects.requireNonNull(planPolicy, "planPolicy"), true);
    }

    /** 兼容既有十二参单测构造器（生产环境由 Spring 调用 @Autowired 全参构造器强制注入）。 */
    public CostBudgetService(ApiKeyBudgetStorePort keys, CostBudgetInvocationMapper invocations,
            CostBudgetSettlementMapper settlements, CostBudgetPeriodMapper periods,
            BudgetPeriodResolver time, BudgetExecutionRegistry registry, UsageOutboxStagerPort outbox,
            UsageOutboxProperties outboxProperties, PlatformTransactionManager manager, LlmCostBudgetLedger llmBudgets,
            TenantCostBudgetLedger tenantBudgets, UserDirectoryPort users) {
        this(keys, invocations, settlements, periods, time, registry, outbox, outboxProperties, manager,
                llmBudgets, tenantBudgets, users, null, false);
    }

    private CostBudgetService(ApiKeyBudgetStorePort keys, CostBudgetInvocationMapper invocations,
            CostBudgetSettlementMapper settlements, CostBudgetPeriodMapper periods,
            BudgetPeriodResolver time, BudgetExecutionRegistry registry, UsageOutboxStagerPort outbox,
            UsageOutboxProperties outboxProperties, PlatformTransactionManager manager, LlmCostBudgetLedger llmBudgets,
            TenantCostBudgetLedger tenantBudgets, UserDirectoryPort users, TenantPlanBudgetPolicy planPolicy,
            boolean ignored) {
        this.llmBudgets = llmBudgets; this.tenantBudgets = tenantBudgets; this.users = users;
        this.keys = keys; this.invocations = invocations; this.settlements = settlements;
        this.periods = periods; this.time = time; this.registry = registry;
        this.outbox = outbox; this.outboxProperties = outboxProperties;
        this.planPolicy = planPolicy;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private <T> T shortTransaction(java.util.function.Function<org.springframework.transaction.TransactionStatus, T> action) {
        for (int attempt = 0; ; attempt++) {
            try { return transaction.execute(action::apply); }
            catch (LlmCostBudgetLedger.ParticipantSetChangedException | org.springframework.dao.PessimisticLockingFailureException conflict) {
                if (attempt >= 2) throw new CostBudgetUnavailableException();
            }
        }
    }
    private void shortTransactionVoid(java.util.function.Consumer<org.springframework.transaction.TransactionStatus> action) {
        shortTransaction(status -> { action.accept(status); return null; });
    }

    public ApiKeyBudgetState lockKey(Long tenantId, Long keyId) {
        ApiKeyBudgetState key = keys.lockBudgetKey(tenantId, keyId);
        if (key == null) throw new ClientException(ApiKeyErrorCodeEnum.API_KEY_NOT_EXIST);
        return key;
    }

    public ApiKeyBudgetState lockOwnedKey(Long tenantId, Long keyId, Long userId) {
        ApiKeyBudgetState key = keys.lockOwnedBudgetKey(tenantId, keyId, userId);
        if (key == null) throw new ClientException(ApiKeyErrorCodeEnum.API_KEY_NOT_EXIST);
        return key;
    }

    private static CostLimitConfig toCostLimitConfig(ApiKeyBudgetState key) {
        return CostLimitConfig.of(key.getCostLimitEnabled(), key.getCostLimitDailyFen(),
                key.getCostLimitWeeklyFen(), key.getCostLimitMonthlyFen(), key.getCostConfigVersion());
    }

    /** 在管理服务的 Key 锁内合并；字段缺失保持、显式 null 清空。 */
    public void merge(ApiKeyBudgetState key, CostLimitPatch patch) {
        if (patch == null) return;
        CostLimitConfig previous = toCostLimitConfig(key);
        if (patch.getExpectedVersion() != null && !previous.version().equals(patch.getExpectedVersion())) {
            throw new ClientException(CostBudgetErrorCodeEnum.VERSION_CONFLICT);
        }
        if (patch.getEnabled() != null) key.setCostLimitEnabled(patch.getEnabled());
        if (patch.isDailyPresent()) key.setCostLimitDailyFen(decimal(patch.getDailyLimitFen()));
        if (patch.isWeeklyPresent()) key.setCostLimitWeeklyFen(decimal(patch.getWeeklyLimitFen()));
        if (patch.isMonthlyPresent()) key.setCostLimitMonthlyFen(decimal(patch.getMonthlyLimitFen()));
        if (Boolean.TRUE.equals(key.getCostLimitEnabled())) {
            if (key.getCostLimitDailyFen() == null && key.getCostLimitWeeklyFen() == null
                    && key.getCostLimitMonthlyFen() == null) throw new ClientException(CostBudgetErrorCodeEnum.INVALID_CONFIG);
            if (!costingEnabled || !outboxProperties.isEnabled()
                    || key.getCostDataReason() != null || !complete(key, time.now())) {
                throw new ClientException(CostBudgetErrorCodeEnum.NOT_READY);
            }
        }
        CostLimitConfig next = toCostLimitConfig(key);
        if (!previous.equals(next)) {
            key.setCostConfigVersion(Long.parseLong(previous.version()) + 1);
        }
    }

    public ApiKeyCostStatusRespDTO status(Long tenantId, Long keyId, Long userId) {
        return shortTransaction(ignored -> {
            ApiKeyBudgetState key = lockOwnedKey(tenantId, keyId, userId);
            return snapshot(key, time.now());
        });
    }

    /** 完整收集 Key 和实际模型命中；任一启用作用域未知时优先 503。 */
    public void check(UserContext ctx, Long serviceId) {
        try {
            shortTransactionVoid(ignored -> {
                var tenant = tenantBudgets.lock(ctx.getCurrentTenantId());
                ApiKeyBudgetState key = ctx.getApiKeyId() == null ? null : lockKey(ctx.getCurrentTenantId(), ctx.getApiKeyId());
                var model = llmBudgets.lock(ctx.getCurrentTenantId(), serviceId);
                joint(tenant, key, model).enforce();
            });
        } catch (CostLimitExceededException | CostBudgetUnavailableException e) { throw e;
        } catch (RuntimeException e) { throw new CostBudgetUnavailableException(); }
    }
    private CostBudgetDecision joint(TenantCostBudgetDO tenant, ApiKeyBudgetState key, LlmCostBudgetDO model) {
        long started = System.nanoTime();
        try {
            if (reconciledBudgets != null && reconciledBudgets.enabled()) {
                return confirmedDecision(tenant, key, model);
            }
            var tenantDecision = tenantBudgets.decision(tenant);
            List<ApiKeyCostStatusRespDTO.Hit> hits = new ArrayList<>(tenantDecision.limits()); boolean unknown = tenantDecision.unavailable();
            if (key != null && Boolean.TRUE.equals(key.getCostLimitEnabled())) {
                var state = snapshot(key, time.now()); hits.addAll(state.limits()); unknown |= "UNKNOWN".equals(state.budgetState());
            }
            var decision = llmBudgets.decision(model); hits.addAll(decision.limits()); unknown |= decision.unavailable();
            if (unknown && !hits.isEmpty()) log.warn("[cost-budget] 联合检查未知，保留已知命中: keyId={}, serviceId={}, knownLimits={}",
                    key == null ? null : key.getApiKeyId(), model.getServiceId(), hits);
            if (metrics != null) {
                if (unknown) metrics.counter("verse.cost.budget.unknown", "reason", "LEDGER_INCOMPLETE").increment();
                else hits.forEach(hit -> metrics.counter("verse.cost.budget.rejections", "scope", hit.scope(), "period", hit.period()).increment());
            }
            return new CostBudgetDecision(hits, unknown);
        } finally {
            if (metrics != null) metrics.timer("verse.cost.budget.check.latency").record(System.nanoTime()-started, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    private CostBudgetDecision confirmedDecision(TenantCostBudgetDO tenant, ApiKeyBudgetState key, LlmCostBudgetDO model) {
        boolean tenantEnabled = planPolicy == null
                ? Boolean.TRUE.equals(tenant.getCostLimitEnabled())
                : planPolicy.isTenantBudgetEffective(tenant);
        boolean modelEnabled = Boolean.TRUE.equals(model.getCostLimitEnabled());
        boolean keyEnabled = key != null && Boolean.TRUE.equals(key.getCostLimitEnabled());
        if (!tenantEnabled && !modelEnabled && !keyEnabled) {
            return new CostBudgetDecision(List.of(), false);
        }
        Instant now = time.now();
        boolean unavailable = tenantEnabled && !tenantBudgets.ready(tenant, now)
                || modelEnabled && !llmBudgets.ready(model, now)
                || keyEnabled && (key.getCostDataReason() != null || !costingEnabled || !outboxProperties.isEnabled());
        if (unavailable) {
            return new CostBudgetDecision(List.of(), true);
        }
        var staged = reconciledBudgets.staged(tenant.getTenantId(), now);
        if (!staged.available()) {
            return new CostBudgetDecision(List.of(), true);
        }
        List<ApiKeyCostStatusRespDTO.Hit> hits = new ArrayList<>();
        for (var period : time.resolve(now)) {
            if (tenantEnabled) {
                BigDecimal tenantLimit = planPolicy == null
                        ? TenantCostBudgetLedger.limit(tenant, period.type())
                        : planPolicy.effectiveTenantLimit(tenant, period.type());
                confirmedHit(hits, "TENANT", period, tenantLimit,
                        staged.include(tenantBudgets.load(tenant, period), period, null, null).getUsedCostFen());
            }
            if (modelEnabled) {
                confirmedHit(hits, "LLM", period, LlmCostBudgetLedger.limit(model, period.type()),
                        staged.include(llmBudgets.load(model, period), period, null, model.getServiceId()).getUsedCostFen());
            }
            if (keyEnabled) {
                confirmedHit(hits, "API_KEY", period, limit(key, period.type()),
                        staged.include(loadPeriod(key, period), period, key.getApiKeyId(), null).getUsedCostFen());
            }
        }
        return new CostBudgetDecision(hits, false);
    }

    private void confirmedHit(List<ApiKeyCostStatusRespDTO.Hit> hits, String scope, BudgetPeriodResolver.Period period,
                              BigDecimal limit, BigDecimal confirmed) {
        if (limit != null && confirmed.compareTo(limit) >= 0) {
            hits.add(new ApiKeyCostStatusRespDTO.Hit(scope, period.type(), time.iso(period.end())));
        }
    }
    public void begin(UserContext ctx, Long serviceId, String requestId, Instant started) {
        begin(ctx, serviceId, requestId, started, BudgetInvocationMode.SYNC);
    }
    public void begin(UserContext ctx, Long serviceId, String requestId, Instant started, BudgetInvocationMode mode) {
        String eventId = String.valueOf(SnowflakeIdUtil.nextId());
        registry.register(requestId, ctx.getCurrentTenantId(), ctx.getApiKeyId(), eventId, mode);
        try {
            shortTransactionVoid(ignored -> {
                var tenant = tenantBudgets.lock(ctx.getCurrentTenantId());
                ApiKeyBudgetState key = ctx.getApiKeyId() == null ? null : lockKey(ctx.getCurrentTenantId(), ctx.getApiKeyId());
                var model = llmBudgets.lock(ctx.getCurrentTenantId(), serviceId); joint(tenant, key, model).enforce();
                var row = new CostBudgetInvocationDO(); row.setId(SnowflakeIdUtil.nextId()); row.setTenantId(ctx.getCurrentTenantId());
                row.setApiKeyId(ctx.getApiKeyId()); row.setSource(ctx.getApiKeyId() == null ? "PLAYGROUND" : "API_KEY");
                row.setRequestId(requestId); row.setEventId(eventId);
                row.setRequestStartedAt(time.local(Instant.ofEpochMilli(started.toEpochMilli())));
                row.setOwnerId(registry.owner()); row.setOwnerGeneration(registry.generation()); row.setState("RUNNING");
                row.setUpdateTime(time.local(time.now())); row.setLastHeartbeatAt(row.getUpdateTime()); row.setLeaseUntil(row.getUpdateTime().plusSeconds(30));
                try {
                    if (invocations.lockRequest(requestId) != null) throw new CostBudgetUnavailableException();
                    if (reconciliation != null) {
                        reconciliation.register(row, ctx.getUserId());
                    }
                    invocations.insert(row); llmBudgets.register(ctx.getCurrentTenantId(), requestId, serviceId);
                }
                catch (RuntimeException storageFailure) {
                    if (storageFailure instanceof CostBudgetUnavailableException) throw storageFailure;
                    if (Boolean.TRUE.equals(tenant.getCostLimitEnabled()) || Boolean.TRUE.equals(model.getCostLimitEnabled()) || key != null && Boolean.TRUE.equals(key.getCostLimitEnabled())) throw storageFailure;
                    tenantBudgets.unavailable(tenant, "INVOCATION_WRITE_FAILED");
                    llmBudgets.unavailable(List.of(model), "INVOCATION_WRITE_FAILED");
                    if (key != null) {
                        keys.markCostDataReason(key.getId(), "INVOCATION_WRITE_FAILED");
                    }
                    untrackedRequests.add(requestId);
                }
            });
        } catch (RuntimeException e) {
            registry.remove(requestId); untrackedRequests.remove(requestId);
            if (e instanceof CostLimitExceededException exceeded) throw exceeded.requestId(requestId);
            if (e instanceof CostBudgetUnavailableException) throw e;
            throw new CostBudgetUnavailableException();
        }
    }
    /** 每次真正发送（含重试/备用）前，先锁全部参与模型再登记目标。 */
    public void permit(UserContext ctx, Long serviceId, String requestId) {
        permit(ctx, serviceId, requestId, attempt(requestId));
    }
    public UpstreamAttemptControl attempt(String requestId) { return registry.attempt(requestId); }
    public void permit(UserContext ctx, Long serviceId, String requestId, UpstreamAttemptControl attempt) {
        attempt.checkActive();
        authorize(ctx, serviceId, requestId);
        attempt.startSending();
    }
    /** SSE 返回响应前取得单次许可；订阅只消费许可，未订阅仍可证明没有上游执行。 */
    public void prepareStream(UserContext ctx, Long serviceId, String requestId) {
        authorize(ctx, serviceId, requestId);
        registry.prepared(requestId, time.now());
    }
    private void authorize(UserContext ctx, Long serviceId, String requestId) {
        if (untrackedRequests.contains(requestId)) {
            shortTransactionVoid(ignored -> {
                var tenant = tenantBudgets.lock(ctx.getCurrentTenantId());
                var key = ctx.getApiKeyId() == null ? null : lockKey(ctx.getCurrentTenantId(), ctx.getApiKeyId());
                var model = llmBudgets.lock(ctx.getCurrentTenantId(), serviceId);
                joint(tenant, key, model).enforce();
                llmBudgets.unavailable(List.of(model), "INVOCATION_WRITE_FAILED");
            });
            return;
        }
        try { shortTransactionVoid(ignored -> {
            var tenant = tenantBudgets.lock(ctx.getCurrentTenantId());
            ApiKeyBudgetState key = ctx.getApiKeyId() == null ? null : lockKey(ctx.getCurrentTenantId(), ctx.getApiKeyId());
            var models = llmBudgets.lockForRequest(ctx.getCurrentTenantId(), requestId, serviceId);
            var invocation = invocations.lockRequest(requestId);
            if (invocation == null || !"RUNNING".equals(invocation.getState()) || !registry.owner().equals(invocation.getOwnerId())
                    || !registry.generation().equals(invocation.getOwnerGeneration()))
                throw new CostBudgetUnavailableException();
            llmBudgets.verifyParticipants(requestId, models);
            var target = models.stream().filter(row -> serviceId.equals(row.getServiceId())).findFirst().orElseThrow();
            joint(tenant, key, target).enforce(); llmBudgets.register(ctx.getCurrentTenantId(), requestId, serviceId);
        }); } catch (CostLimitExceededException exceeded) { throw exceeded.requestId(requestId); }
        catch (CostBudgetUnavailableException unavailable) { throw unavailable; }
        catch (RuntimeException failure) { throw new CostBudgetUnavailableException(); }
    }

    public void sent(String requestId) { registry.sent(requestId); }
    public void subscribe(String requestId) { registry.subscribe(requestId); registry.sent(requestId); }

    /** 传输入口在调用适配器之前提交本次发送意图。 */
    public Long recordUpstreamIntent(Long tenantId, String requestId, Long serviceId, String provider,
                                    ModelOperation operation) {
        if (reconciliation == null || untrackedRequests.contains(requestId)) {
            return null;
        }
        return reconciliation.intent(tenantId, requestId, serviceId, provider, operation);
    }

    public void recordUpstreamRejection(Long attemptId, UpstreamExecutionOutcome outcome) {
        if (reconciliation != null) {
            reconciliation.recordRejection(attemptId, outcome);
        }
    }

    /** 通用拒绝不能证明上游未计费，启用后不据此重试或切备用。 */
    public boolean blocksAmbiguousRetry(UpstreamExecutionOutcome outcome) {
        return outcome == UpstreamExecutionOutcome.REJECTED && reconciliation != null && reconciliation.enabled();
    }

    /** 证据落库失败时原终态路径仍会接管，上游成功响应不受旁路失败影响。 */
    public void recordUpstreamCompletion(Long attemptId, String requestId, com.yonagi.verse.modules.usage.api.UsageBreakdown usage) {
        if (reconciliation != null && attemptId != null) {
            try {
                reconciliation.completeAttempt(attemptId, requestId, usage);
            } catch (RuntimeException failure) {
                log.warn("[cost-budget] 上游终态证据待原结算接管: requestId={}", requestId, failure);
            }
        }
    }

    public void finalizing(String requestId) { registry.finalizing(requestId); }
    public boolean hasUpstream(String requestId) { return registry.executed(requestId); }
    public UpstreamExecutionOutcome outcome(String requestId) {
        var local = registry.local(requestId);
        return local == null ? UpstreamExecutionOutcome.UNKNOWN : local.state().outcome();
    }
    public void noteFailure(String requestId, String stage, String code) { registry.fail(requestId, stage, code); }

    /** 无订阅或在发送前被韧性规则拒绝时，必须证明没有实际上游执行。 */
    public void abandon(UserContext ctx, String requestId) {
        if (!registry.noUpstream(requestId)) return;
        var local = registry.local(requestId);
        try {
            boolean cleaned = shortTransaction(ignored -> {
                tenantBudgets.lock(ctx.getCurrentTenantId());
                if (ctx.getApiKeyId() != null) lockKey(ctx.getCurrentTenantId(), ctx.getApiKeyId());
                var models = llmBudgets.lockForRequest(ctx.getCurrentTenantId(), requestId, null);
                CostBudgetInvocationDO row = invocations.lockRequest(requestId);
                llmBudgets.verifyParticipants(requestId, models);
                if (local == null || !Objects.equals(local.tenantId(), ctx.getCurrentTenantId())
                        || !Objects.equals(local.keyId(), ctx.getApiKeyId()) || pendingSnapshots.containsKey(requestId)) return false;
                if (row == null) return untrackedRequests.contains(requestId);
                if (!registry.owner().equals(row.getOwnerId()) || !registry.generation().equals(row.getOwnerGeneration())
                        || !Objects.equals(local.eventId(), row.getEventId()) || !Objects.equals(local.tenantId(), row.getTenantId())
                        || !Objects.equals(local.keyId(), row.getApiKeyId())) return false;
                if ("NO_UPSTREAM".equals(row.getState())) return true;
                if (!("RUNNING".equals(row.getState()) || "UNKNOWN".equals(row.getState())
                        && "OWNER_UNCONFIRMED".equals(row.getLastErrorCode()) && row.getFailureCode() == null)) return false;
                if (settlements.lockRequest(row.getTenantId(), requestId) != null) return false;
                row.setState("NO_UPSTREAM"); copyFailure(row);
                if (reconciliation != null) {
                    reconciliation.abandoned(row);
                }
                row.setUpdateTime(time.local(time.now())); invocations.updateById(row);
                return true;
            });
            if (cleaned) { registry.remove(requestId); untrackedRequests.remove(requestId); }
        } catch (RuntimeException failure) {
            log.warn("[cost-budget] 未发送调用清理待重试: requestId={}", requestId, failure);
        } finally { if (local != null) local.state().deferCleanup(time.now()); }
    }

    public void retryUnsentCleanup() {
        for (var local : registry.pendingCleanup(time.now())) {
            abandon(new UserContext().setCurrentTenantId(local.tenantId()).setApiKeyId(local.keyId()), local.requestId());
        }
    }

    private void copyFailure(CostBudgetInvocationDO row) {
        var failure = registry.failure(row.getRequestId());
        if (row.getFailureCode() == null && failure != null) {
            row.setFailureStage(failure.stage()); row.setFailureCode(failure.code());
        }
    }

    private boolean complete(ApiKeyBudgetState key, Instant now) {
        if (reconciledBudgets != null && reconciledBudgets.enabled()) {
            return true;
        }
        var unfinished = invocations.unfinished(key.getTenantId(), key.getApiKeyId(), time.earliest(now));
        if (unfinished.size() > 1000) return false;
        if (unfinished.stream().anyMatch(row -> !"RUNNING".equals(row.getState()))) return false;
        return registry.confirmed(unfinished).size() == unfinished.size();
    }

    private ApiKeyCostStatusRespDTO snapshot(ApiKeyBudgetState key, Instant now) {
        boolean enabled = Boolean.TRUE.equals(key.getCostLimitEnabled());
        String availability = key.getCostDataReason() == null ? "READY" : "UNAVAILABLE";
        if ("READY".equals(availability) && (!costingEnabled || !outboxProperties.isEnabled() || !complete(key, now))) {
            availability = "UNAVAILABLE";
        }
        var staged = "READY".equals(availability)
                ? CostReconciliationBudgetRead.stagedWhenEnabled(reconciledBudgets, key.getTenantId(), now)
                : CostReconciliationBudgetRead.StagedCosts.EMPTY;
        if (!staged.available()) {
            availability = "UNAVAILABLE";
        }
        boolean ready = "READY".equals(availability);
        List<ApiKeyCostStatusRespDTO.PeriodStatus> details = new ArrayList<>();
        List<ApiKeyCostStatusRespDTO.Hit> hits = new ArrayList<>();
        for (BudgetPeriodResolver.Period period : time.resolve(now)) {
            BigDecimal limit = limit(key, period.type());
            CostBudgetPeriodDO row = ready ? staged.include(loadPeriod(key, period), period, key.getApiKeyId(), null) : null;
            Boolean exceeded = row == null ? null : limit != null && row.getUsedCostFen().compareTo(limit) >= 0;
            boolean effective = enabled && Boolean.TRUE.equals(exceeded);
            if (effective) hits.add(new ApiKeyCostStatusRespDTO.Hit("API_KEY", period.type(), time.iso(period.end())));
            details.add(new ApiKeyCostStatusRespDTO.PeriodStatus(period.type(), time.iso(period.start()), time.iso(period.end()),
                    amount(limit), row == null ? null : amount(row.getUsedCostFen()),
                    row == null || limit == null ? null : amount(limit.subtract(row.getUsedCostFen()).max(BigDecimal.ZERO)),
                    exceeded, effective, row == null ? null : String.valueOf(row.getCalculatedCount()),
                    row == null ? null : String.valueOf(row.getUnpricedCount()),
                    row == null ? null : String.valueOf(row.getUncalculableCount()),
                    row == null ? null : String.valueOf(row.getNotChargeableCount())));
        }
        // 按真实结束时间选择主原因；同刻月、周、日稳定排序。
        hits.sort(Comparator.comparing(ApiKeyCostStatusRespDTO.Hit::periodEnd).reversed()
                .thenComparingInt(hit -> switch (hit.period()) { case "MONTH" -> 0; case "WEEK" -> 1; default -> 2; }));
        String state = !enabled ? "DISABLED" : !ready ? "UNKNOWN" : hits.isEmpty() ? "AVAILABLE" : "LIMITED";
        return new ApiKeyCostStatusRespDTO(String.valueOf(key.getApiKeyId()), toCostLimitConfig(key), "CNY", "Asia/Shanghai",
                time.iso(time.local(now)), availability, state, hits.isEmpty() ? null : hits.getFirst().periodEnd(), details, hits);
    }

    /** READY 的缺行仍从账本覆盖重建，不能把已有账本当成零。 */
    private CostBudgetPeriodDO loadPeriod(ApiKeyBudgetState key, BudgetPeriodResolver.Period period) {
        CostBudgetPeriodDO row = periods.lockPeriod(key.getTenantId(), key.getApiKeyId(), period.type(), period.start());
        if (row != null) return row;
        row = emptyPeriod(key, period);
        if (reconciledBudgets != null && reconciledBudgets.enabled()) {
            reconciledBudgets.rebuild(row, key.getApiKeyId(), null);
        } else {
            for (CostBudgetSettlementDO fact : settlements.history(key.getTenantId(), key.getApiKeyId(), period.start())) {
                if (Boolean.TRUE.equals(fact.getBudgetApplied()) && fact.getRequestStartedAt().isBefore(period.end())) {
                    add(row, fact);
                }
            }
        }
        periods.insert(row);
        return row;
    }
    private CostBudgetPeriodDO emptyPeriod(ApiKeyBudgetState key, BudgetPeriodResolver.Period period) {
        CostBudgetPeriodDO row = new CostBudgetPeriodDO(); row.setId(SnowflakeIdUtil.nextId());
        row.setTenantId(key.getTenantId()); row.setScopeId(key.getApiKeyId()); row.setScopeType("API_KEY");
        row.setPeriodType(period.type()); row.setPeriodStart(period.start()); row.setPeriodEnd(period.end());
        row.setUsedCostFen(BigDecimal.ZERO); row.setCalculatedCount(0L); row.setUnpricedCount(0L);
        row.setUncalculableCount(0L); row.setNotChargeableCount(0L); row.setRebuildVersion(0L);
        row.setUpdateTime(time.local(time.now())); return row;
    }

    /** 终态结算失败不改写成功的上游响应；持久化栅栏使后续已开启请求 503。 */
    public void settle(TokenUsageEvent event) {
        settle(event, null);
    }

    /** 内部成功证据与原终态一起重试，不由交付状态重新推断是否执行成功。 */
    public void settle(TokenUsageEvent event, UpstreamCompletionProof proof) {
        settle(new PendingSettlement(event, proof));
    }

    private void settle(PendingSettlement snapshot) {
        TokenUsageEvent event = snapshot.event();
        long started = System.nanoTime();
        registry.finalizing(event.getRequestId());
        pendingSnapshots.putIfAbsent(event.getRequestId(), snapshot);
        try {
            String eventId = shortTransaction(ignored -> stage(event, snapshot.proof()));
            apply(eventId);
            registry.remove(event.getRequestId());
            pendingSnapshots.remove(event.getRequestId()); untrackedRequests.remove(event.getRequestId());
        } catch (RuntimeException e) {
            log.error("[cost-budget] 终态待恢复: requestId={}, keyId={}", event.getRequestId(), event.getApiKeyId(), e);
            markUnknown(event.getTenantId(), event.getApiKeyId(), event.getRequestId(),
                    e instanceof CostBudgetSnapshot.ConflictException ? "SNAPSHOT_CONFLICT" : "SETTLEMENT_FAILED");
        } finally {
            if (metrics != null) metrics.timer("verse.cost.budget.settlement.latency").record(System.nanoTime()-started, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    /** 暂存失败但进程仍存活时重放原始终态；不重新生成费用。 */
    public void retryLocalSnapshots() { List.copyOf(pendingSnapshots.values()).forEach(this::settle); }

    /** 只返回同一调用已分配的身份，不改变预算状态；独立活动采集复用该恢复契约。 */
    public String usageEventId(TokenUsageEvent event) {
        var invocation=invocations.selectOne(Wrappers.lambdaQuery(CostBudgetInvocationDO.class)
                .eq(CostBudgetInvocationDO::getRequestId,event.getRequestId()));
        if (invocation==null) return DigestUtil.sha256Hex(event.getSource()+":"+event.getTenantId()+":"+event.getRequestId());
        if (!java.util.Objects.equals(invocation.getTenantId(),event.getTenantId())
                || !java.util.Objects.equals(invocation.getApiKeyId(),event.getApiKeyId())
                || !java.util.Objects.equals(invocation.getSource(),event.getSource())
                || invocation.getRequestStartedAt()==null || invocation.getRequestStartedAt().atZone(BudgetPeriodResolver.ZONE).toInstant().toEpochMilli()!=event.getRequestStartedAt().toEpochMilli())
            throw new IllegalStateException("USAGE_IDENTITY_CONFLICT");
        return invocation.getEventId();
    }

    private String stage(TokenUsageEvent event, UpstreamCompletionProof proof) {
        tenantBudgets.lock(event.getTenantId());
        ApiKeyBudgetState key = event.getApiKeyId() == null ? null : lockKey(event.getTenantId(), event.getApiKeyId());
        var models = llmBudgets.lockForRequest(event.getTenantId(), event.getRequestId(), event.getServiceId());
        CostBudgetInvocationDO invocation = invocations.lockRequest(event.getRequestId());
        llmBudgets.verifyParticipants(event.getRequestId(), models);
        if (invocation != null) { event.setEventId(invocation.getEventId()); event.setKey(invocation.getEventId()); }
        else {
            event.setEventId(DigestUtil.sha256Hex(event.getSource() + ":" + event.getTenantId() + ":" + event.getRequestId()));
            event.setKey(event.getEventId());
        }
        CostBudgetSettlementDO existing = settlements.lockEvent(event.getEventId());
        if (reconciliation != null) {
            reconciliation.prepareTerminal(event, invocation, existing, proof);
        }
        CostBudgetSnapshot.validate(event);
        String payload = JSON.toJSONString(event);
        String hash = CostBudgetSnapshot.fingerprint(event);
        if (existing != null) {
            if (!hash.equals(existing.getPayloadHash())
                    && (reconciliation == null || !reconciliation.retainCorrectedConflict(invocation)
                    && !reconciliation.retainsVerifiedAutomaticEvidence(invocation, existing))) {
                throw new CostBudgetSnapshot.ConflictException();
            }
            return existing.getEventId();
        }
        if (invocation != null && "NO_UPSTREAM".equals(invocation.getState())) throw new CostBudgetSnapshot.ConflictException();
        CostBudgetSettlementDO row = new CostBudgetSettlementDO(); row.setId(SnowflakeIdUtil.nextId());
        row.setEventId(event.getEventId()); row.setTenantId(event.getTenantId()); row.setUserId(event.getUserId());
        row.setApiKeyId(event.getApiKeyId()); row.setServiceId(event.getServiceId()); row.setSource(event.getSource());
        row.setOperation(event.getOperation()); row.setRequestId(event.getRequestId());
        row.setRequestStartedAt(time.local(event.getRequestStartedAt())); row.setCostStatus(event.getCostResult().status().name());
        row.setEstimatedCostFen(event.getCostResult().estimatedCostFen()); row.setCurrency("CNY");
        row.setEventPayloadJson(payload); row.setPayloadHash(hash); row.setBudgetApplied(false); row.setOrigin("LIVE");
        row.setCreateTime(time.local(time.now())); settlements.insert(row);
        if (invocation != null) {
            copyFailure(invocation);
            invocation.setState("FINALIZING"); invocation.setUpdateTime(row.getCreateTime());
            if (reconciliation != null) {
                reconciliation.staged(invocation, event);
            }
            invocations.updateById(invocation);
        }
        return row.getEventId();
    }

    public void apply(String eventId) {
        apply(eventId, null, 0);
    }

    public void applyReconciliationReplay(String eventId, Long caseId, long expectedVersion) {
        apply(eventId, Objects.requireNonNull(caseId, "caseId"), expectedVersion);
    }

    private void apply(String eventId, Long caseId, long expectedVersion) {
        CostBudgetSettlementDO lookup = settlements.selectOne(Wrappers.lambdaQuery(CostBudgetSettlementDO.class)
                .eq(CostBudgetSettlementDO::getEventId, eventId));
        if (lookup == null) return;
        boolean active = reconciledBudgets != null && reconciledBudgets.enabled();
        boolean stagedAlertChecked = !active || Boolean.TRUE.equals(lookup.getBudgetApplied())
                || !CostStatus.CALCULATED.name().equals(lookup.getCostStatus()) || tryCaptureConfirmedAlerts(lookup);
        shortTransactionVoid(ignored -> {
            users.lockResourceOwner(lookup.getUserId());
            var tenant = tenantBudgets.lock(lookup.getTenantId());
            ApiKeyBudgetState key = lookup.getApiKeyId() == null ? null : lockKey(lookup.getTenantId(), lookup.getApiKeyId());
            var models = llmBudgets.lockForRequest(lookup.getTenantId(), lookup.getRequestId(), lookup.getServiceId());
            CostBudgetInvocationDO invocation = invocations.lockRequest(lookup.getRequestId());
            llmBudgets.verifyParticipants(lookup.getRequestId(), models);
            if (caseId != null && (reconciliation == null
                    || !reconciliation.acceptsReplay(invocation, caseId, expectedVersion))) {
                return;
            }
            CostBudgetSettlementDO row = settlements.lockEvent(eventId);
            if (Boolean.TRUE.equals(row.getBudgetApplied())) return;
            if (invocation != null && "NO_UPSTREAM".equals(invocation.getState())) throw new CostBudgetSnapshot.ConflictException();
            Instant started = row.getRequestStartedAt().atZone(BudgetPeriodResolver.ZONE).toInstant();
            boolean alreadyCorrected = reconciliation != null && reconciliation.hasAdjustment(invocation);
            if (!alreadyCorrected) {
                tenantBudgets.apply(tenant, row);
                if (key != null) {
                    for (BudgetPeriodResolver.Period period : time.resolve(started)) {
                        CostBudgetPeriodDO cumulative = loadPeriod(key, period);
                        add(cumulative, row);
                        cumulative.setUpdateTime(time.local(time.now()));
                        periods.updateById(cumulative);
                    }
                }
            }
            TokenUsageEvent event = JSON.parseObject(row.getEventPayloadJson(), TokenUsageEvent.class);
            if (invocation != null) {
                // 已持久化未知费用不代表上游未收费；保留预算栅栏，禁止用零金额放行。
                boolean unknownExecution = !alreadyCorrected && (reconciliation != null && reconciliation.activeRequest(invocation)
                        ? CostStatus.UNCALCULABLE.name().equals(row.getCostStatus())
                        : event.getExecutionOutcome() == UpstreamExecutionOutcome.UNKNOWN);
                invocation.setState(unknownExecution ? "UNKNOWN" : "SETTLED");
                if (unknownExecution && invocation.getLastErrorCode() == null) invocation.setLastErrorCode("UPSTREAM_RESULT_UNKNOWN");
                copyFailure(invocation);
                if (reconciliation != null) {
                    reconciliation.applied(invocation, CostStatus.valueOf(row.getCostStatus()));
                }
                invocation.setUpdateTime(time.local(time.now())); invocations.updateById(invocation);
            }
            if (reconciliation != null) {
                if (alreadyCorrected) {
                    reconciliation.reviewLateConflict(invocation, row);
                } else {
                    reconciliation.resolveFromOriginal(invocation, CostStatus.valueOf(row.getCostStatus()));
                }
            }
            if (!alreadyCorrected) {
                var model = models.stream().filter(candidate -> row.getServiceId().equals(candidate.getServiceId())).findFirst().orElseThrow();
                llmBudgets.apply(model, row);
                if (!active) {
                    llmBudgets.capture(model);
                    tenantBudgets.capture(tenant);
                }
            }
            if ("LIVE".equals(row.getOrigin())) outbox.stage(event, row.getEventPayloadJson(), time.local(time.now()));
            row.setBudgetApplied(true); row.setAppliedAt(time.local(time.now())); settlements.updateById(row);

        });
        if (!stagedAlertChecked) {
            tryCaptureConfirmedAlerts(lookup);
        }
    }

    private boolean tryCaptureConfirmedAlerts(CostBudgetSettlementDO fact) {
        try {
            return captureConfirmedAlerts(fact.getTenantId(), fact.getServiceId(), fact.getRequestStartedAt());
        } catch (RuntimeException failure) {
            log.warn("[cost-budget] 阈值告警待后续复核 eventId={}", fact.getEventId(), failure);
            return false;
        }
    }

    /** 原账已提交。告警评估使用独立事务，故障不回滚暂存或费用更正。 */
    public boolean captureConfirmedAlerts(Long tenantId, Long serviceId, LocalDateTime requestedAt) {
        Instant now = time.now();
        if (reconciledBudgets == null || time.resolve(now).stream()
                .noneMatch(period -> !requestedAt.isBefore(period.start()) && requestedAt.isBefore(period.end()))) {
            return true;
        }
        return shortTransaction(ignored -> {
            var tenant = tenantBudgets.lock(tenantId);
            var model = llmBudgets.lock(tenantId, serviceId);
            boolean tenantReady = Boolean.TRUE.equals(tenant.getCostLimitEnabled()) && tenantBudgets.ready(tenant, now);
            boolean modelReady = Boolean.TRUE.equals(model.getCostLimitEnabled()) && llmBudgets.ready(model, now);
            if (!tenantReady && !modelReady) {
                return true;
            }
            var staged = reconciledBudgets.staged(tenantId, now);
            if (!staged.available()) {
                return false;
            }
            if (tenantReady) {
                tenantBudgets.capture(tenant, now, staged);
            }
            if (modelReady) {
                llmBudgets.capture(model, now, staged);
            }
            return true;
        });
    }

    static void add(CostBudgetPeriodDO row, CostBudgetSettlementDO fact) {
        change(row, fact, 1);
    }

    static void replace(CostBudgetPeriodDO row, CostBudgetSettlementDO previous, CostBudgetSettlementDO next) {
        if (previous != null) {
            change(row, previous, -1);
        }
        if (next != null) {
            change(row, next, 1);
        }
    }

    private static void change(CostBudgetPeriodDO row, CostBudgetSettlementDO fact, int direction) {
        switch (CostStatus.valueOf(fact.getCostStatus())) {
            case CALCULATED -> {
                BigDecimal used = row.getUsedCostFen().add(fact.getEstimatedCostFen().multiply(BigDecimal.valueOf(direction)));
                if (used.signum() < 0 || used.precision() - used.scale() > 47 || used.scale() > 18) {
                    throw new IllegalStateException("invalid budget amount");
                }
                row.setUsedCostFen(used);
                row.setCalculatedCount(adjustCount(row.getCalculatedCount(), direction));
            }
            case UNPRICED -> row.setUnpricedCount(adjustCount(row.getUnpricedCount(), direction));
            case UNCALCULABLE -> row.setUncalculableCount(adjustCount(row.getUncalculableCount(), direction));
            case NOT_CHARGEABLE -> row.setNotChargeableCount(adjustCount(row.getNotChargeableCount(), direction));
        }
    }

    private static long adjustCount(long current, int direction) {
        long updated = Math.addExact(current, direction);
        if (updated < 0) {
            throw new IllegalStateException("invalid budget count");
        }
        return updated;
    }

    /** 调用方已锁定预算和原请求。必须在插入更正事实之前加载旧累计。 */
    void adjustContribution(TenantCostBudgetDO tenant, ApiKeyBudgetState key, List<LlmCostBudgetDO> models,
                            CostBudgetSettlementDO previous, CostBudgetSettlementDO next) {
        var started = next.getRequestStartedAt().atZone(BudgetPeriodResolver.ZONE).toInstant();
        for (var period : time.resolve(started)) {
            updateContribution(tenantBudgets.load(tenant, period), previous, next);
            if (key != null) {
                updateContribution(loadPeriod(key, period), previous, next);
            }
            for (var model : models) {
                boolean remove = previous != null && Objects.equals(model.getServiceId(), previous.getServiceId());
                boolean insert = Objects.equals(model.getServiceId(), next.getServiceId());
                if (remove || insert) {
                    updateContribution(llmBudgets.load(model, period), remove ? previous : null, insert ? next : null);
                }
            }
        }
    }

    private void updateContribution(CostBudgetPeriodDO row, CostBudgetSettlementDO previous, CostBudgetSettlementDO next) {
        replace(row, previous, next);
        row.setUpdateTime(time.local(time.now()));
        periods.updateById(row);
    }
    public void markUnknown(Long tenantId, Long keyId, String requestId, String reason) {
        registry.fail(requestId, "SETTLEMENT", reason);
        registry.finalizing(requestId);
        try {
            shortTransactionVoid(ignored -> {
                var tenant = tenantBudgets.lock(tenantId);
                ApiKeyBudgetState key = keyId == null ? null : lockKey(tenantId, keyId);
                var models = llmBudgets.lockForRequest(tenantId, requestId, null);
                CostBudgetInvocationDO invocation = invocations.lockRequest(requestId);
                llmBudgets.verifyParticipants(requestId, models);
                if (invocation != null && !"SETTLED".equals(invocation.getState()) && !"NO_UPSTREAM".equals(invocation.getState())) {
                    invocation.setState("UNKNOWN");
                    if (invocation.getLastErrorCode() == null) invocation.setLastErrorCode(reason);
                    copyFailure(invocation);
                    invocation.setUpdateTime(time.local(time.now())); invocations.updateById(invocation);
                }
                if ("SNAPSHOT_CONFLICT".equals(reason)) tenantBudgets.unavailable(tenant, reason);
                if ("SNAPSHOT_CONFLICT".equals(reason)) llmBudgets.unavailable(models, reason);
                if ("SNAPSHOT_CONFLICT".equals(reason) && key != null) {
                    key.setCostDataReason(reason);
                    keys.markCostDataReason(key.getId(), reason);
                }
            });
        } catch (RuntimeException e) { log.error("[cost-budget] 异常栅栏未写入，执行确认已停止: requestId={}", requestId, e); }
    }

    /** 覆盖重建，不把扫描结果再次追加；有未完成终态时保持不可用。 */
    public void rebuild(Long tenantId, Long keyId) {
        shortTransactionVoid(ignored -> {
            ApiKeyBudgetState key = lockKey(tenantId, keyId);
            Instant now = time.now();
            boolean active = reconciledBudgets != null && reconciledBudgets.enabled();
            var facts = active ? List.<CostBudgetSettlementDO>of() : settlements.history(tenantId, keyId, time.earliest(now));
            if (!complete(key, now) || facts.stream().anyMatch(row -> !Boolean.TRUE.equals(row.getBudgetApplied()))) {
                throw new IllegalStateException("unfinished cost snapshot");
            }
            for (var period : time.resolve(now)) {
                CostBudgetPeriodDO current = periods.lockPeriod(tenantId, keyId, period.type(), period.start());
                CostBudgetPeriodDO rebuilt = emptyPeriod(key, period);
                if (active) {
                    reconciledBudgets.rebuild(rebuilt, keyId, null);
                }
                for (var fact : facts) {
                    if (!fact.getRequestStartedAt().isBefore(period.start()) && fact.getRequestStartedAt().isBefore(period.end())) {
                        add(rebuilt, fact);
                    }
                }
                if (current == null) periods.insert(rebuilt);
                else {
                    rebuilt.setId(current.getId()); rebuilt.setRebuildVersion(current.getRebuildVersion() + 1);
                    periods.updateById(rebuilt);
                }
            }
            keys.clearCostDataReason(tenantId, keyId);
        });
    }

    public void recoverInvocation(CostBudgetInvocationDO lookup) {
        if (registry.owner().equals(lookup.getOwnerId()) && registry.generation().equals(lookup.getOwnerGeneration())
                && registry.expireWaiting(lookup.getRequestId(), time.now())) {
            abandon(new UserContext().setCurrentTenantId(lookup.getTenantId()).setApiKeyId(lookup.getApiKeyId()), lookup.getRequestId());
        }
        shortTransactionVoid(ignored -> {
            tenantBudgets.lock(lookup.getTenantId());
            if (lookup.getApiKeyId() != null) lockKey(lookup.getTenantId(), lookup.getApiKeyId());
            var models = llmBudgets.lockForRequest(lookup.getTenantId(), lookup.getRequestId(), null);
            CostBudgetInvocationDO row = invocations.lockRequest(lookup.getRequestId());
            llmBudgets.verifyParticipants(lookup.getRequestId(), models);
            if (row == null || "SETTLED".equals(row.getState()) || "NO_UPSTREAM".equals(row.getState())
                    || "FINALIZING".equals(row.getState())) return;
            boolean active = registry.confirm(row);
            row.setState(active ? "RUNNING" : "UNKNOWN");
            row.setUpdateTime(time.local(time.now()));
            if (active) { row.setLastHeartbeatAt(row.getUpdateTime()); row.setLeaseUntil(row.getUpdateTime().plusSeconds(30)); }
            else if (row.getLastErrorCode() == null) row.setLastErrorCode("OWNER_UNCONFIRMED");
            invocations.updateById(row);
        });
    }

    /** 无锁批量只读模型预算不可用/耗尽提示（Fail-Safe：数据库异常时返回空集，由执行期强锁兜底）。 */
    @Override
    public Set<Long> findKnownUnavailableOrExhaustedModelIds(Long tenantId, Collection<Long> serviceIds) {
        try {
            return llmBudgets.findKnownUnavailableOrExhaustedModelIds(tenantId, serviceIds);
        } catch (RuntimeException failure) {
            log.debug("[cost-budget] 无锁批量预算软提示查询失败，降级为空提示: tenantId={}", tenantId, failure);
            return Set.of();
        }
    }

    private static BigDecimal limit(ApiKeyBudgetState key, String type) {
        return switch (type) { case "DAY" -> key.getCostLimitDailyFen(); case "WEEK" -> key.getCostLimitWeeklyFen();
            default -> key.getCostLimitMonthlyFen(); };
    }
    private static BigDecimal decimal(String value) { return value == null ? null : new BigDecimal(value); }
    private static String amount(BigDecimal value) { return value == null ? null : value.stripTrailingZeros().toPlainString(); }
}
