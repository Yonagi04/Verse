package com.yonagi.verse.modules.budget.service;
import com.yonagi.verse.modules.llm.api.UpstreamCompletionProof;
import com.yonagi.verse.modules.llm.api.CostBudgetUnavailableException;
import com.yonagi.verse.common.util.BudgetPeriodResolver;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.async.api.ReliableDomainEventPublisher;
import com.yonagi.verse.modules.budget.infra.messaging.event.CostReconciliationEvent;
import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.api.CostStatus;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.budget.infra.entity.CostBudgetInvocationDO;
import com.yonagi.verse.modules.budget.infra.entity.CostBudgetSettlementDO;
import com.yonagi.verse.modules.budget.infra.entity.CostReconciliationAttemptDO;
import com.yonagi.verse.modules.budget.infra.entity.CostReconciliationAdjustmentDO;
import com.yonagi.verse.modules.budget.infra.entity.CostReconciliationCaseDO;
import com.yonagi.verse.modules.budget.infra.mapper.CostBudgetInvocationMapper;
import com.yonagi.verse.modules.budget.infra.mapper.CostReconciliationAdjustmentMapper;
import com.yonagi.verse.modules.budget.infra.mapper.CostReconciliationAttemptMapper;
import com.yonagi.verse.modules.budget.infra.mapper.CostReconciliationCaseMapper;
import com.yonagi.verse.modules.budget.infra.mapper.CostReconciliationScanMapper;
import com.yonagi.verse.modules.usage.api.UpstreamExecutionOutcome;
import com.yonagi.verse.modules.usage.api.CostResult;
import com.yonagi.verse.modules.llm.api.PricingResolverPort;
import com.yonagi.verse.modules.usage.api.UsageBreakdown;
import com.yonagi.verse.modules.usage.api.ReconciliationSwitchPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;

/** 持久化恢复所需的最小证据，禁止写入提示词、凭据或上游正文。 */
@Component
@RequiredArgsConstructor
public class CostReconciliationTracking implements ReconciliationSwitchPort {
    private final CostReconciliationScanMapper scans;
    private final CostReconciliationAttemptMapper attempts;
    private final CostReconciliationCaseMapper cases;
    private final CostReconciliationAdjustmentMapper adjustments;
    private final CostBudgetInvocationMapper invocations;
    private final PricingResolverPort prices;
    private final ReconciliationEvidence evidence;
    private final BudgetPeriodResolver time;
    private final ReliableDomainEventPublisher events;
    private final CostReconciliationSignals signals;

    @Value("${verse.llm.cost-reconciliation.capture-enabled:false}")
    private boolean captureEnabled;

    public boolean enabled() {
        return generation() > 0;
    }

    private boolean captures() {
        // 启用后读取和幂等保护绑定数据库代次，运维暂停扫描不切回旧账。
        return captureEnabled || enabled();
    }

    private long generation() {
        Long generation = scans.activationGeneration();
        if (generation == null) {
            throw new IllegalStateException("missing reconciliation activation marker");
        }
        return generation;
    }

    void register(CostBudgetInvocationDO invocation, Long userId) {
        long generation = generation();
        invocation.setOriginalUserId(Objects.requireNonNull(userId, "invocation user"));
        invocation.setReconciliationGeneration(generation);
        invocation.setReconciliationDisposition(generation > 0 || captureEnabled ? "TRACKING" : "CLEAR");
    }

    /** 在供应商传输之前提交。原调用锁与恢复撤销发送资格使用同一行。 */
    @Transactional(rollbackFor = Exception.class)
    public Long intent(Long tenantId, String requestId, Long serviceId, String provider,
                       ModelOperation operation) {
        if (!captures()) {
            return null;
        }
        var observed = invocations.selectOne(Wrappers.lambdaQuery(CostBudgetInvocationDO.class)
                .eq(CostBudgetInvocationDO::getRequestId, requestId));
        if (observed == null || !Objects.equals(observed.getTenantId(), tenantId)) {
            throw new CostBudgetUnavailableException();
        }
        var started = observed.getRequestStartedAt().atZone(BudgetPeriodResolver.ZONE).toInstant();
        var price = prices.resolve(tenantId, serviceId, started);
        var invocation = invocations.lockRequest(requestId);
        if (invocation == null || !Objects.equals(observed.getEventId(), invocation.getEventId())) {
            throw new CostBudgetUnavailableException();
        }
        if (!Objects.equals(tenantId, invocation.getTenantId()) || !"RUNNING".equals(invocation.getState()) || invocation.getOriginalUserId() == null) {
            throw new CostBudgetUnavailableException();
        }
        var previous = attempts.latest(requestId);
        if (previous != null && !"NOT_SENT".equals(previous.getOutcome()) && !"REJECTED".equals(previous.getOutcome())) {
            throw new CostBudgetUnavailableException();
        }
        var row = new CostReconciliationAttemptDO();
        row.setRequestId(requestId);
        row.setAttemptNo(previous == null ? 1 : Math.addExact(previous.getAttemptNo(), 1));
        row.setServiceId(serviceId);
        row.setProvider(provider);
        row.setOperation(operation.name());
        row.setPricingJson(JSON.toJSONString(price));
        row.setOutcome("INTENT");
        attempts.insert(row);
        return row.getId();
    }

    public void recordRejection(Long attemptId, UpstreamExecutionOutcome outcome) {
        // 影子阶段兼容旧重试，启用后通用 HTTP 拒绝只说明传输结果，不能证明费用为零。
        if (attemptId != null && (outcome == UpstreamExecutionOutcome.NOT_SENT
                || outcome == UpstreamExecutionOutcome.REJECTED && !enabled())) {
            attempts.update(Wrappers.lambdaUpdate(CostReconciliationAttemptDO.class)
                    .eq(CostReconciliationAttemptDO::getId, attemptId)
                    .eq(CostReconciliationAttemptDO::getOutcome, "INTENT")
                    .set(CostReconciliationAttemptDO::getOutcome, outcome.name()));
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void completeAttempt(Long attemptId, String requestId, UsageBreakdown usage) {
        if (attemptId == null) {
            return;
        }
        var invocation = invocations.lockRequest(requestId);
        if (invocation == null) {
            return;
        }
        var attempt = attempts.selectById(attemptId);
        if (attempt == null || !Objects.equals(requestId, attempt.getRequestId())
                || !("INTENT".equals(attempt.getOutcome()) || "COMPLETED".equals(attempt.getOutcome()))) {
            return;
        }
        evidence.recordVerifiedCompletion(attempt, usage);
        attempts.updateById(attempt);
        advanceCaseWithProof(invocation, attempt);
    }

    private void advanceCaseWithProof(CostBudgetInvocationDO invocation, CostReconciliationAttemptDO attempt) {
        var result = evidence.automatic(attempt);
        if (result.status() != CostStatus.CALCULATED || !enabled()) {
            return;
        }
        var row = cases.lockRequest(invocation.getTenantId(), invocation.getRequestId());
        if (row == null || !Objects.equals(row.getAttemptId(), attempt.getId())) {
            return;
        }
        if ("PENDING".equals(row.getState())) {
            queueLateAutomatic(invocation, row);
        } else if ("RESOLVED".equals(row.getState()) && !Boolean.TRUE.equals(row.getReviewRequired())) {
            var adjustment = adjustments.latest(row.getId());
            if (adjustment != null && contradicts(attempt, result, adjustment)) {
                flagReview(row);
            }
        }
    }

    void queueLateAutomatic(CostBudgetInvocationDO invocation, CostReconciliationCaseDO row) {
        row.setState("AUTO");
        row.setVersion(Math.addExact(row.getVersion(), 1));
        row.setAutomaticDeadlineAt(time.local(time.now()).plusMinutes(5));
        cases.updateById(row);
        var event = new CostReconciliationEvent();
        event.setEventId("cost-reconciliation-late-" + row.getId() + "-" + row.getVersion());
        event.setKey(String.valueOf(row.getTenantId()));
        event.setAutomaticCaseId(row.getId());
        event.setAutomaticCaseVersion(row.getVersion());
        events.publish(event, row.getTenantId());
    }

    private boolean contradicts(CostReconciliationAttemptDO attempt, CostResult result,
                                CostReconciliationAdjustmentDO adjustment) {
        return !result.status().name().equals(adjustment.getCostStatus())
                || adjustment.getCostFen() == null || result.estimatedCostFen().compareTo(adjustment.getCostFen()) != 0
                || !Objects.equals(attempt.getServiceId(), adjustment.getServiceId())
                || attempt.getUsageJson() != null && adjustment.getUsageJson() != null
                && !Objects.equals(JSON.parseObject(attempt.getUsageJson(), ReconciliationEvidence.Tokens.class),
                JSON.parseObject(adjustment.getUsageJson(), ReconciliationEvidence.Tokens.class));
    }

    void prepareTerminal(TokenUsageEvent event, CostBudgetInvocationDO invocation, CostBudgetSettlementDO original) {
        prepareTerminal(event, invocation, original, null);
    }

    void prepareTerminal(TokenUsageEvent event, CostBudgetInvocationDO invocation, CostBudgetSettlementDO original,
                         UpstreamCompletionProof proof) {
        if (invocation == null || !captures()) {
            return;
        }
        var trackedCase = findCase(invocation);
        if (invocation.getOriginalUserId() == null) {
            if (trackedCase == null && (invocation.getReconciliationGeneration() == null
                    || invocation.getReconciliationGeneration() == 0)) {
                return;
            }
            throw new CostBudgetSnapshot.ConflictException();
        }
        Long originalUser = invocation.getOriginalUserId();
        if (!Objects.equals(invocation.getTenantId(), event.getTenantId())
                || !Objects.equals(invocation.getApiKeyId(), event.getApiKeyId())
                || !Objects.equals(invocation.getSource(), event.getSource())
                || event.getRequestStartedAt() == null
                || invocation.getRequestStartedAt().atZone(BudgetPeriodResolver.ZONE).toInstant().toEpochMilli()
                != event.getRequestStartedAt().toEpochMilli()
                || !Objects.equals(originalUser, event.getUserId())) {
            throw new CostBudgetSnapshot.ConflictException();
        }
        var attempt = attempts.latest(invocation.getRequestId());
        if (proof != null) {
            if (attempt == null || !Objects.equals(proof.attemptId(), attempt.getId())
                    || !Objects.equals(proof.requestId(), invocation.getRequestId())
                    || !Objects.equals(proof.requestId(), event.getRequestId())
                    || !Objects.equals(proof.requestId(), attempt.getRequestId())
                    || !Objects.equals(proof.serviceId(), attempt.getServiceId())
                    || !Objects.equals(proof.serviceId(), event.getServiceId())
                    || !Objects.equals(proof.operation(), attempt.getOperation())
                    || !Objects.equals(proof.operation(), event.getOperation())
                    || event.getExecutionOutcome() != UpstreamExecutionOutcome.COMPLETED
                    || !("INTENT".equals(attempt.getOutcome()) || "COMPLETED".equals(attempt.getOutcome()))) {
                throw new CostBudgetSnapshot.ConflictException();
            }
            // 原请求锁内先应用证据，再生成费用快照，取消不能抢先固化未知费用。
            evidence.recordVerifiedCompletion(attempt, proof.usage());
        }
        if (attempt != null && Objects.equals(attempt.getServiceId(), event.getServiceId())
                && Objects.equals(attempt.getOperation(), event.getOperation())) {
            evidence.recordTerminal(attempt, event);
            attempts.updateById(attempt);
            if (trackedCase != null || original != null) {
                advanceCaseWithProof(invocation, attempt);
            }
        } else {
            attempt = null;
        }
        if (invocation.getReconciliationGeneration() == null || invocation.getReconciliationGeneration() == 0) {
            return;
        }
        if (original != null) {
            var stored = JSON.parseObject(original.getEventPayloadJson(), TokenUsageEvent.class);
            event.setCostResult(stored.getCostResult());
            event.setPricingSnapshot(stored.getPricingSnapshot());
            return;
        }
        event.setPricingSnapshot(attempt == null ? null : evidence.price(attempt));
        event.setCostResult(attempt == null ? CostResult.of(CostStatus.UNCALCULABLE) : evidence.automatic(attempt));
    }

    void staged(CostBudgetInvocationDO invocation, TokenUsageEvent event) {
        // 与既有 invocation UPDATE 合并，避免正常调用新增工作表写入。
        if (!"CASE".equals(invocation.getReconciliationDisposition())
                && invocation.getReconciliationGeneration() != null && invocation.getReconciliationGeneration() > 0) {
            invocation.setReconciliationDisposition("TRACKING");
        }
    }

    void applied(CostBudgetInvocationDO invocation, CostStatus status) {
        if (invocation != null && !"CASE".equals(invocation.getReconciliationDisposition())) {
            invocation.setReconciliationDisposition(status == CostStatus.UNCALCULABLE
                    && invocation.getReconciliationGeneration() != null && invocation.getReconciliationGeneration() > 0
                    ? "TRACKING" : "CLEAR");
        }
    }

    void abandoned(CostBudgetInvocationDO invocation) {
        invocation.setReconciliationDisposition("CLEAR");
    }

    CostReconciliationCaseDO findCase(CostBudgetInvocationDO invocation) {
        if (invocation == null || !enabled()) {
            return null;
        }
        return cases.selectOne(Wrappers.lambdaQuery(CostReconciliationCaseDO.class)
                .eq(CostReconciliationCaseDO::getTenantId, invocation.getTenantId())
                .eq(CostReconciliationCaseDO::getRequestId, invocation.getRequestId()));
    }

    boolean hasAdjustment(CostBudgetInvocationDO invocation) {
        var current = findCase(invocation);
        return current != null && adjustments.exists(Wrappers.lambdaQuery(CostReconciliationAdjustmentDO.class)
                .eq(CostReconciliationAdjustmentDO::getCaseId, current.getId()));
    }

    /** 调用方已锁原请求，防止旧重放事件跨过后到证据的案件版本。 */
    boolean acceptsReplay(CostBudgetInvocationDO invocation, Long caseId, long expectedVersion) {
        var row = findCase(invocation);
        return row != null && Objects.equals(row.getId(), caseId)
                && CostReconciliationCorrectionService.acceptsAutomatic(row, expectedVersion);
    }

    /** 同一已更正请求迟到的矛盾证据保留在尝试和复核状态中，原快照及金额继续有效。 */
    boolean retainCorrectedConflict(CostBudgetInvocationDO invocation) {
        if (!hasAdjustment(invocation)) {
            return false;
        }
        flagReview(cases.lockRequest(invocation.getTenantId(), invocation.getRequestId()));
        return true;
    }

    boolean retainsVerifiedAutomaticEvidence(CostBudgetInvocationDO invocation, CostBudgetSettlementDO original) {
        if (!CostStatus.UNCALCULABLE.name().equals(original.getCostStatus())) {
            return false;
        }
        var row = findCase(invocation);
        return row != null && "AUTO".equals(row.getState()) && row.getAttemptId() != null
                && evidence.automatic(attempts.selectById(row.getAttemptId())).status() == CostStatus.CALCULATED;
    }

    boolean activeRequest(CostBudgetInvocationDO invocation) {
        if (invocation == null || !enabled()) {
            return false;
        }
        return invocation.getReconciliationGeneration() != null && invocation.getReconciliationGeneration() > 0
                || findCase(invocation) != null;
    }

    void resolveFromOriginal(CostBudgetInvocationDO invocation, CostStatus status) {
        if (status == CostStatus.UNCALCULABLE || findCase(invocation) == null) {
            return;
        }
        var row = cases.lockRequest(invocation.getTenantId(), invocation.getRequestId());
        if ("PENDING".equals(row.getState()) || "AUTO".equals(row.getState()) || "REVIEW".equals(row.getState())) {
            row.setState("RESOLVED");
            row.setVersion(Math.addExact(row.getVersion(), 1));
            row.setResolvedAt(time.local(time.now()));
            cases.updateById(row);
            signals.batchChanged(row);
        }
    }

    void reviewLateConflict(CostBudgetInvocationDO invocation, CostBudgetSettlementDO original) {
        if (CostStatus.UNCALCULABLE.name().equals(original.getCostStatus()) || findCase(invocation) == null) {
            return;
        }
        var row = cases.lockRequest(invocation.getTenantId(), invocation.getRequestId());
        var correction = adjustments.latest(row.getId());
        if (correction == null || Boolean.TRUE.equals(row.getReviewRequired())) {
            return;
        }
        boolean sameAmount = original.getEstimatedCostFen() == null ? correction.getCostFen() == null
                : correction.getCostFen() != null && original.getEstimatedCostFen().compareTo(correction.getCostFen()) == 0;
        if (!sameAmount || !Objects.equals(original.getCostStatus(), correction.getCostStatus())
                || !Objects.equals(original.getServiceId(), correction.getServiceId())) {
            flagReview(row);
        }
    }

    private void flagReview(CostReconciliationCaseDO row) {
        if (!Boolean.TRUE.equals(row.getReviewRequired())) {
            row.setReviewRequired(true);
            row.setVersion(Math.addExact(row.getVersion(), 1));
            cases.updateById(row);
        }
    }
}
