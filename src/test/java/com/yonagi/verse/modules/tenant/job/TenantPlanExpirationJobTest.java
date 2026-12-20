package com.yonagi.verse.modules.tenant.job;

import com.yonagi.verse.modules.tenant.infra.config.TenantPlanProperties;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.service.TenantPlanExpirationService;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.TimeUnit;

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
 * 验证 {@link TenantPlanExpirationJob} 键集游标分页扫描、单租户异常隔离与开关控制。
 */
class TenantPlanExpirationJobTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Test
    void expirationJobPaginatesByKeysetCursorIsolatesErrorsAndHandlesDisabledAndLockGuards() throws Exception {
        TenantPlanProperties props = new TenantPlanProperties();
        props.setExpirationEnabled(false);
        props.setExpirationBatchSize(2);
        props.setExpirationBufferMinutes(15);

        TenantMapper mapper = mock(TenantMapper.class);
        TenantPlanExpirationService expSvc = mock(TenantPlanExpirationService.class);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);

        TenantPlanExpirationJob job = new TenantPlanExpirationJob(props, mapper, expSvc, redisson);
        ReflectionTestUtils.setField(job, "clock", Clock.fixed(Instant.parse("2026-12-20T02:00:00Z"), SHANGHAI));

        // 1. 开关关闭
        job.runExpirationScan();
        verify(redisson, never()).getLock(anyString());
        props.setExpirationEnabled(true);

        // 2. getLock / tryLock 异常 / 未获锁 / 中断
        doThrow(new RuntimeException("redis down")).when(redisson).getLock(anyString());
        job.runExpirationScan();
        org.mockito.Mockito.doReturn(lock).when(redisson).getLock(anyString());
        doThrow(new RuntimeException("err")).when(lock).tryLock(0L, TimeUnit.SECONDS);
        job.runExpirationScan();
        org.mockito.Mockito.doReturn(false).when(lock).tryLock(0L, TimeUnit.SECONDS);
        job.runExpirationScan();
        doThrow(new InterruptedException("stop")).when(lock).tryLock(0L, TimeUnit.SECONDS);
        job.runExpirationScan();
        assertTrue(Thread.interrupted());

        // 3. 首页满批（2 条，其中 1 条抛异常）-> 游标翻第 2 页（1 条不满批结束）+ 解锁异常不逃逸
        org.mockito.Mockito.doReturn(true).when(lock).tryLock(0L, TimeUnit.SECONDS);
        LocalDateTime t1Exp = LocalDateTime.of(2026, 12, 19, 10, 0);
        LocalDateTime t2Exp = LocalDateTime.of(2026, 12, 19, 12, 0);
        LocalDateTime t3Exp = LocalDateTime.of(2026, 12, 19, 14, 0);
        TenantDO t1 = tenant(1L, t1Exp, null);
        TenantDO t2 = tenant(2L, t2Exp, null);
        TenantDO t3 = tenant(3L, t3Exp, null);

        when(mapper.selectDueForExpirationFirstPage(any(), eq(2))).thenReturn(List.of(t1, t2));
        when(mapper.selectDueForExpirationAfterCursor(any(), eq(t2Exp), eq(2L), eq(2))).thenReturn(List.of(t3));
        doThrow(new RuntimeException("item fail")).when(expSvc).processExpiredCandidate(t1);
        doThrow(new RuntimeException("unlock fail")).when(lock).unlock();

        job.runExpirationScan();

        verify(expSvc).processExpiredCandidate(t1);
        verify(expSvc).processExpiredCandidate(t2);
        verify(expSvc).processExpiredCandidate(t3);
        verify(lock).unlock();

        // 4. 上轮残留超前游标自动重置回首页且空批正常退出；正常 unlock 完成
        org.mockito.Mockito.doNothing().when(lock).unlock();
        ReflectionTestUtils.setField(job, "resumeCursorExpireAt", LocalDateTime.of(2027, 1, 1, 0, 0));
        ReflectionTestUtils.setField(job, "resumeCursorTenantId", 99L);
        when(mapper.selectDueForExpirationFirstPage(any(), eq(2))).thenReturn(List.of());
        job.runExpirationScan();
        verify(mapper, never()).selectDueForExpirationAfterCursor(any(), eq(LocalDateTime.of(2027, 1, 1, 0, 0)),
                anyLong(), anyInt());

        // 5. 未超前游标直接走 afterCursor 且返回 null 批时清空游标退出
        LocalDateTime pastCursor = LocalDateTime.of(2026, 12, 18, 0, 0);
        ReflectionTestUtils.setField(job, "resumeCursorExpireAt", pastCursor);
        ReflectionTestUtils.setField(job, "resumeCursorTenantId", 50L);
        when(mapper.selectDueForExpirationAfterCursor(any(), eq(pastCursor), eq(50L), eq(2))).thenReturn(null);
        job.runExpirationScan();
        verify(mapper).selectDueForExpirationAfterCursor(any(), eq(pastCursor), eq(50L), eq(2));

        // 6. 满批但末条 planExpireAt == null 时安全清空游标退出
        TenantDO nullExp = tenant(4L, null, null);
        TenantDO nullId = tenant(null, t1Exp, null);
        when(mapper.selectDueForExpirationFirstPage(any(), eq(2))).thenReturn(List.of(t1, nullExp));
        job.runExpirationScan();
        when(mapper.selectDueForExpirationFirstPage(any(), eq(2))).thenReturn(List.of(t1, nullId));
        job.runExpirationScan();
    }

    private static TenantDO tenant(Long id, LocalDateTime exp, LocalDateTime grace) {
        TenantDO t = new TenantDO();
        t.setTenantId(id);
        t.setPlanExpireAt(exp);
        t.setPlanGraceUntil(grace);
        return t;
    }
}
