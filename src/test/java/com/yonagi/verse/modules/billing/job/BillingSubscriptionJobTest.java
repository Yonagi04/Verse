package com.yonagi.verse.modules.billing.job;

import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionNoticeMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingWebhookEventMapper;
import com.yonagi.verse.modules.billing.service.BillingRemoteUnbindExecutor;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionNoticeService;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionRenewalExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link BillingSubscriptionJob} 6 阶段优先级编排、白天窗口门控、单条异常隔离及 {@link BillingWebhookCleanupJob} 提醒清理编排。
 */
class BillingSubscriptionJobTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Test
    void subscriptionJobRunsAllSixPhasesIsolatesErrorsAndRespectsAlipayDaytimeWindow() throws Exception {
        BillingProperties props = new BillingProperties();
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingRemoteUnbindExecutor unbindExec = mock(BillingRemoteUnbindExecutor.class);
        BillingSubscriptionRenewalExecutor renewalExec = mock(BillingSubscriptionRenewalExecutor.class);
        BillingSubscriptionNoticeService noticeSvc = mock(BillingSubscriptionNoticeService.class);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        when(redisson.getLock(anyString())).thenReturn(lock);

        BillingSubscriptionJob job = new BillingSubscriptionJob(
                props, subMapper, unbindExec, renewalExec, noticeSvc, redisson, meters);
        // 10:00 CST（支付宝白天窗口内）
        ReflectionTestUtils.setField(job, "clock", Clock.fixed(Instant.parse("2026-12-20T02:00:00Z"), SHANGHAI));

        // 1. 开关关闭直接跳过
        props.getAutoRenew().setJobEnabled(false);
        job.runSubscriptionCycle();
        verify(redisson, never()).getLock(anyString());
        props.getAutoRenew().setJobEnabled(true);

        // 2. 获取锁异常 / 未获锁 / 被中断均不执行业务且不记指标
        when(redisson.getLock(anyString())).thenThrow(new RuntimeException("redis down"));
        job.runSubscriptionCycle();
        org.mockito.Mockito.doReturn(lock).when(redisson).getLock(anyString());

        doThrow(new RuntimeException("tryLock err")).when(lock).tryLock(0L, TimeUnit.SECONDS);
        job.runSubscriptionCycle();
        org.mockito.Mockito.doReturn(false).when(lock).tryLock(0L, TimeUnit.SECONDS);
        job.runSubscriptionCycle();
        doThrow(new InterruptedException("stop")).when(lock).tryLock(0L, TimeUnit.SECONDS);
        job.runSubscriptionCycle();
        assertTrue(Thread.interrupted());
        verify(subMapper, never()).selectDueForRemoteUnbind(any(), anyInt());

        // 3. 白天正常执行全部 6 个阶段，并验证每阶段单条异常隔离与解锁异常不逃逸
        org.mockito.Mockito.doReturn(true).when(lock).tryLock(0L, TimeUnit.SECONDS);
        BillingSubscriptionDO s1 = sub("SUB_1");
        BillingSubscriptionDO s2 = sub("SUB_2");
        when(subMapper.selectDueForRemoteUnbind(any(), anyInt())).thenReturn(List.of(s1, s2));
        when(subMapper.selectDueForRetryByProvider(eq("PAST_DUE"), eq("STRIPE"), any(), anyInt()))
                .thenReturn(List.of(s1, s2));
        when(subMapper.selectDueForRetryByProvider(eq("PAST_DUE"), eq("ALIPAY"), any(), anyInt()))
                .thenReturn(List.of(s1, s2));
        when(subMapper.selectDueForRetryByProvider(eq("ACTIVE"), eq("ALIPAY"), any(), anyInt()))
                .thenReturn(List.of(s1, s2));
        when(subMapper.selectDueForRetryByProvider(eq("PENDING_SIGN"), eq("ALIPAY"), any(), anyInt()))
                .thenReturn(List.of(s1));
        when(subMapper.selectDueForRetryByProvider(eq("PENDING_SIGN"), eq("STRIPE"), any(), anyInt()))
                .thenReturn(List.of(s2));
        when(subMapper.selectDueForNotice(any(), anyInt())).thenReturn(List.of(s1, s2));

        doThrow(new RuntimeException("e1")).when(unbindExec).executeUnbind(s1);
        doThrow(new RuntimeException("e2")).when(renewalExec).executeStripePastDueRetry(s1);
        doThrow(new RuntimeException("e3")).when(renewalExec).executeAlipayRenewal(s1);
        doThrow(new RuntimeException("e4")).when(renewalExec).reconcilePendingSign(s1);
        doThrow(new RuntimeException("e5")).when(noticeSvc).processDuePreRenewalNotice(s1);
        doThrow(new RuntimeException("unlock err")).when(lock).unlock();

        job.runSubscriptionCycle();

        verify(unbindExec).executeUnbind(s2);
        verify(renewalExec).executeStripePastDueRetry(s2);
        verify(renewalExec, org.mockito.Mockito.times(2)).executeAlipayRenewal(s2);
        verify(renewalExec).reconcilePendingSign(s2);
        verify(noticeSvc).processDuePreRenewalNotice(s2);
        verify(noticeSvc).retryPendingNotices(anyInt(), anyLong());
        assertEquals(1L, meters.timer("verse.billing.subscription.job.duration").count());

        // 4. 夜间 02:00 CST：跳过支付宝 ACTIVE 阶段，仍扫 PAST_DUE（宽限期满即时终结），且各阶段返回 null 列表、正常解锁
        org.mockito.Mockito.doNothing().when(lock).unlock();
        ReflectionTestUtils.setField(job, "clock", Clock.fixed(Instant.parse("2026-12-19T18:00:00Z"), SHANGHAI));
        org.mockito.Mockito.reset(subMapper);
        when(subMapper.selectDueForRemoteUnbind(any(), anyInt())).thenReturn(null);
        when(subMapper.selectDueForRetryByProvider(anyString(), anyString(), any(), anyInt())).thenReturn(null);
        when(subMapper.selectDueForNotice(any(), anyInt())).thenReturn(null);
        job.runSubscriptionCycle();
        verify(subMapper).selectDueForRetryByProvider(eq("PAST_DUE"), eq("ALIPAY"), any(), anyInt());
        verify(subMapper, never()).selectDueForRetryByProvider(eq("ACTIVE"), eq("ALIPAY"), any(), anyInt());

        // 5. 白天全部阶段返回 null 列表 + 监控注册抛出异常被安全消化
        ReflectionTestUtils.setField(job, "clock", Clock.fixed(Instant.parse("2026-12-20T02:00:00Z"), SHANGHAI));
        io.micrometer.core.instrument.MeterRegistry brokenMeters =
                mock(io.micrometer.core.instrument.MeterRegistry.class);
        when(brokenMeters.timer(
                anyString(), org.mockito.ArgumentMatchers.<Iterable<io.micrometer.core.instrument.Tag>>any()))
                .thenThrow(new RuntimeException("meter down"));
        BillingSubscriptionJob brokenMeterJob = new BillingSubscriptionJob(
                props, subMapper, unbindExec, renewalExec, noticeSvc, redisson, brokenMeters);
        ReflectionTestUtils.setField(brokenMeterJob, "clock",
                Clock.fixed(Instant.parse("2026-12-20T02:00:00Z"), SHANGHAI));
        brokenMeterJob.runSubscriptionCycle();
        verify(subMapper).selectDueForRetryByProvider(eq("ACTIVE"), eq("ALIPAY"), any(), anyInt());
    }

    @Test
    void subscriptionJobStopsRemainingPhasesWhenRunBudgetExhausted() throws Exception {
        BillingProperties props = new BillingProperties();
        props.getAutoRenew().setRunBudgetMs(1000L);
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingRemoteUnbindExecutor unbindExec = mock(BillingRemoteUnbindExecutor.class);
        BillingSubscriptionRenewalExecutor renewalExec = mock(BillingSubscriptionRenewalExecutor.class);
        BillingSubscriptionNoticeService noticeSvc = mock(BillingSubscriptionNoticeService.class);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(0L, TimeUnit.SECONDS)).thenReturn(true);

        BillingSubscriptionJob job = new BillingSubscriptionJob(
                props, subMapper, unbindExec, renewalExec, noticeSvc, redisson, new SimpleMeterRegistry());
        ReflectionTestUtils.setField(job, "clock", Clock.fixed(Instant.parse("2026-12-20T02:00:00Z"), SHANGHAI));

        BillingSubscriptionDO s1 = sub("SUB_BUDGET_1");
        BillingSubscriptionDO s2 = sub("SUB_BUDGET_2");
        when(subMapper.selectDueForRemoteUnbind(any(), anyInt())).thenReturn(List.of(s1, s2));
        org.mockito.Mockito.doAnswer(inv -> {
            Thread.sleep(1050L);
            return null;
        }).when(unbindExec).executeUnbind(s1);

        job.runSubscriptionCycle();

        verify(unbindExec).executeUnbind(s1);
        verify(unbindExec, never()).executeUnbind(s2);
        verify(subMapper, never()).selectDueForRetryByProvider(anyString(), anyString(), any(), anyInt());
        verify(subMapper, never()).selectDueForNotice(any(), anyInt());
        verify(noticeSvc, never()).retryPendingNotices(anyInt(), anyLong());
    }

    @Test
    void webhookCleanupJobCleansExpiredSubscriptionNoticesInBatches() throws Exception {
        BillingProperties props = new BillingProperties();
        props.getWebhookCleanup().setBatchSize(50);
        props.getWebhookCleanup().setMaxRowsPerRun(100);
        BillingWebhookEventMapper eventMapper = mock(BillingWebhookEventMapper.class);
        BillingSubscriptionNoticeMapper noticeMapper = mock(BillingSubscriptionNoticeMapper.class);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(0L, TimeUnit.SECONDS)).thenReturn(true);

        BillingWebhookCleanupJob cleanupJob = new BillingWebhookCleanupJob(
                props, eventMapper, noticeMapper, redisson);
        List<Long> full50 = java.util.stream.LongStream.rangeClosed(1L, 50L).boxed().toList();
        when(eventMapper.selectExpiredIdsByStatus(eq("PROCESSED"), any(), eq(50))).thenReturn(full50, List.of(51L));
        when(eventMapper.selectExpiredIdsByStatus(eq("IGNORED"), any(), anyInt())).thenReturn(null);
        when(eventMapper.deleteByIds(full50)).thenReturn(50);
        when(eventMapper.deleteByIds(List.of(51L))).thenReturn(0);
        when(noticeMapper.selectExpiredTerminalIds(any(), eq(50))).thenReturn(full50, List.of(51L, 52L));
        when(noticeMapper.deleteByIds(full50)).thenReturn(50);
        when(noticeMapper.deleteByIds(List.of(51L, 52L))).thenReturn(0);

        cleanupJob.cleanupExpiredEvents();
        verify(eventMapper).deleteByIds(full50);
        verify(noticeMapper).deleteByIds(full50);
        verify(noticeMapper).deleteByIds(List.of(51L, 52L));
        verify(lock).unlock();

        // 提醒为空列表与 3 参无 noticeMapper 构造器
        when(noticeMapper.selectExpiredTerminalIds(any(), eq(50))).thenReturn(null);
        when(eventMapper.selectExpiredIdsByStatus(anyString(), any(), anyInt())).thenReturn(List.of());
        cleanupJob.cleanupExpiredEvents();
        BillingWebhookCleanupJob legacy3Arg = new BillingWebhookCleanupJob(props, eventMapper, redisson);
        legacy3Arg.cleanupExpiredEvents();

        // 提醒清理异常不阻断解锁；InterruptedException 恢复中断；getLock 异常直接返回
        when(noticeMapper.selectExpiredTerminalIds(any(), eq(50))).thenThrow(new RuntimeException("sql err"));
        cleanupJob.cleanupExpiredEvents();
        doThrow(new InterruptedException("stop")).when(lock).tryLock(0L, TimeUnit.SECONDS);
        cleanupJob.cleanupExpiredEvents();
        assertTrue(Thread.interrupted());
        when(redisson.getLock(anyString())).thenThrow(new RuntimeException("redis down"));
        cleanupJob.cleanupExpiredEvents();
    }

    private static BillingSubscriptionDO sub(String no) {
        BillingSubscriptionDO s = new BillingSubscriptionDO();
        s.setSubscriptionNo(no);
        return s;
    }
}
