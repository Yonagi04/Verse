package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.modules.billing.domain.BillingRefundStatus;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 自动原路退款独立数据库事务协作服务（严格承载 TX-R1 抢占/续租与 TX-R2 终态/退避落库，绝不持有事务调用外部网关）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingRefundTxService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long[] REFUND_BACKOFF_SECONDS = {30L, 60L, 120L, 300L, 900L, 1800L};

    private final BillingRefundMapper refundMapper;
    private final BillingOrderMapper orderMapper;
    private final BillingProperties properties;
    private final MeterRegistry meterRegistry;
    private final Clock clock = Clock.system(SHANGHAI);

    /**
     * TX-R1：原子抢占 {@code PENDING} 或租约到期的 {@code PROCESSING} 退款任务，写入 60s 安全租约并同步递增尝试次数。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public ClaimResult claimForExecutionTx(Long refundId) {
        BillingRefundDO refund = refundMapper.selectByRefundId(refundId);
        if (refund == null) {
            return new ClaimResult(ClaimOutcome.SKIPPED, null, false);
        }
        BillingRefundStatus status = BillingRefundStatus.fromCode(refund.getStatus());
        if (status == null || status.isTerminal()) {
            return new ClaimResult(ClaimOutcome.SKIPPED, refund, false);
        }

        int maxAttempts = Math.max(1, properties.getAutoRefund().getMaxAttempts());
        int prevRetry = refund.getRetryCount() == null ? 0 : refund.getRetryCount();
        if (prevRetry >= maxAttempts) {
            int marked = refundMapper.casMarkManualRequired(
                    refund.getId(), refund.getVersion(), "RETRY_EXHAUSTED", "自动退款达到最大尝试次数上限");
            if (marked == 1) {
                orderMapper.casMarkRefundRequiredFromRefunding(refund.getOrderNo(), "RETRY_EXHAUSTED");
                recordRefundMetric(refund.getProvider(), refund.getReasonCode(), "manual_required");
                log.error("billing_refund_retry_exhausted refundNo={} orderNo={} tenantId={} provider={} "
                                + "targetTradeNo={} retryCount={}",
                        refund.getRefundNo(), refund.getOrderNo(), refund.getTenantId(), refund.getProvider(),
                        refund.getTargetProviderTradeNo(), prevRetry);
            }
            return new ClaimResult(ClaimOutcome.EXHAUSTED, refundMapper.selectByRefundId(refundId), false);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        long leaseSeconds = Math.max(30L, properties.getAutoRefund().getProcessingLeaseSeconds());
        LocalDateTime leaseUntil = now.plusSeconds(leaseSeconds);

        int updated;
        if (status == BillingRefundStatus.PENDING) {
            updated = refundMapper.casClaimPending(refund.getId(), refund.getVersion(), leaseUntil);
        } else {
            if (refund.getNextRetryAt() != null && refund.getNextRetryAt().isAfter(now)) {
                return new ClaimResult(ClaimOutcome.LEASE_ACTIVE, refund, false);
            }
            updated = refundMapper.casClaimExpiredProcessing(refund.getId(), refund.getVersion(), now, leaseUntil);
        }

        BillingRefundDO latest = refundMapper.selectByRefundId(refundId);
        if (updated != 1 || latest == null) {
            return new ClaimResult(ClaimOutcome.CONTENDED, latest, false);
        }
        boolean strictFirstSend = status == BillingRefundStatus.PENDING
                && prevRetry == 0
                && (latest.getProviderRefundNo() == null || latest.getProviderRefundNo().isBlank());
        return new ClaimResult(ClaimOutcome.CLAIMED, latest, strictFirstSend);
    }

    /** TX-R2（成功）：推进退款单至 {@code SUCCEEDED}，并带 {@code fulfilled_at IS NULL} 守卫推进订单至 {@code REFUNDED}。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BillingRefundDO markSucceededTx(Long refundId,
                                           Long expectedVersion,
                                           String providerRefundNo,
                                           LocalDateTime refundedAt) {
        LocalDateTime effectiveRefundedAt = refundedAt == null ? LocalDateTime.now(clock) : refundedAt;
        int updated = refundMapper.casMarkSucceeded(
                refundId, expectedVersion, blankToNull(providerRefundNo), effectiveRefundedAt);
        BillingRefundDO latest = refundMapper.selectByRefundId(refundId);
        if (updated == 1 && latest != null) {
            int orderUpdated = orderMapper.casMarkRefunded(latest.getOrderNo());
            recordRefundMetric(latest.getProvider(), latest.getReasonCode(), "succeeded");
            log.info("billing_refund_succeeded refundNo={} orderNo={} tenantId={} provider={} "
                            + "targetTradeNo={} providerRefundNo={} refundAmountMinor={} orderUpdated={}",
                    latest.getRefundNo(), latest.getOrderNo(), latest.getTenantId(), latest.getProvider(),
                    latest.getTargetProviderTradeNo(), latest.getProviderRefundNo(),
                    latest.getRefundAmountMinor(), orderUpdated);
        }
        return latest;
    }

    /** TX-R2（处理中或可重试故障）：未超上限则按指数退避延后重试，已达上限则降级为 {@code MANUAL_REQUIRED}。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BillingRefundDO scheduleRetryOrExhaustTx(Long refundId,
                                                    Long expectedVersion,
                                                    String providerRefundNo,
                                                    String failureCode,
                                                    String failureMessage) {
        BillingRefundDO current = refundMapper.selectByRefundId(refundId);
        if (current == null) {
            return null;
        }
        int maxAttempts = Math.max(1, properties.getAutoRefund().getMaxAttempts());
        int attempts = current.getRetryCount() == null ? 0 : current.getRetryCount();
        if (attempts >= maxAttempts) {
            return markManualRequiredTx(
                    refundId, expectedVersion,
                    blankToNull(failureCode) == null ? "RETRY_EXHAUSTED" : failureCode,
                    truncate(failureMessage, 255),
                    "manual_required");
        }

        int backoffIndex = Math.min(Math.max(0, attempts - 1), REFUND_BACKOFF_SECONDS.length - 1);
        LocalDateTime nextRetryAt = LocalDateTime.now(clock).plusSeconds(REFUND_BACKOFF_SECONDS[backoffIndex]);
        int updated = refundMapper.casScheduleRetry(
                refundId, expectedVersion, blankToNull(providerRefundNo),
                truncate(blankToNull(failureCode), 64), truncate(blankToNull(failureMessage), 255), nextRetryAt);
        BillingRefundDO latest = refundMapper.selectByRefundId(refundId);
        if (updated == 1 && latest != null) {
            recordRefundMetric(latest.getProvider(), latest.getReasonCode(), "processing");
            log.warn("billing_refund_retry_scheduled refundNo={} orderNo={} tenantId={} provider={} "
                            + "retryCount={} nextRetryAt={} failureCode={}",
                    latest.getRefundNo(), latest.getOrderNo(), latest.getTenantId(), latest.getProvider(),
                    latest.getRetryCount(), nextRetryAt, failureCode);
        }
        return latest;
    }

    /** TX-R2（终态拒绝或命中已履约屏障）：转 {@code MANUAL_REQUIRED} 并同步降级 {@code REFUNDING} 订单至 {@code REFUND_REQUIRED}。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public BillingRefundDO markManualRequiredTx(Long refundId,
                                                Long expectedVersion,
                                                String failureCode,
                                                String failureMessage,
                                                String metricOutcome) {
        String safeCode = truncate(blankToNull(failureCode) == null ? "REFUND_MANUAL_REQUIRED" : failureCode, 64);
        String safeMessage = truncate(blankToNull(failureMessage), 255);
        int updated = refundMapper.casMarkManualRequired(refundId, expectedVersion, safeCode, safeMessage);
        BillingRefundDO latest = refundMapper.selectByRefundId(refundId);
        if (updated == 1 && latest != null) {
            orderMapper.casMarkRefundRequiredFromRefunding(latest.getOrderNo(), safeCode);
            recordRefundMetric(latest.getProvider(), latest.getReasonCode(),
                    blankToNull(metricOutcome) == null ? "manual_required" : metricOutcome);
            log.error("billing_refund_manual_required refundNo={} orderNo={} tenantId={} provider={} "
                            + "targetTradeNo={} refundAmountMinor={} failureCode={} message={}",
                    latest.getRefundNo(), latest.getOrderNo(), latest.getTenantId(), latest.getProvider(),
                    latest.getTargetProviderTradeNo(), latest.getRefundAmountMinor(), safeCode, safeMessage);
        }
        return latest;
    }

    private void recordRefundMetric(String provider, String reason, String outcome) {
        meterRegistry.counter("verse.billing.refund.total",
                "provider", provider == null ? "UNKNOWN" : provider,
                "reason", reason == null ? "UNKNOWN" : reason,
                "outcome", outcome).increment();
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    /** TX-R1 抢占结果枚举。 */
    public enum ClaimOutcome {
        /** 抢占成功，可进入事务外网关调用。 */
        CLAIMED,
        /** 处于有效 60s 安全租约内，不可重发但允许只读查单。 */
        LEASE_ACTIVE,
        /** 已被其他线程并发抢占。 */
        CONTENDED,
        /** 重试次数耗尽，已自动熔断转 MANUAL_REQUIRED。 */
        EXHAUSTED,
        /** 退款单不存在或已终态，无需执行。 */
        SKIPPED
    }

    /** TX-R1 抢占结果快照。 */
    public record ClaimResult(ClaimOutcome outcome, BillingRefundDO refund, boolean strictFirstSend) {
    }
}
