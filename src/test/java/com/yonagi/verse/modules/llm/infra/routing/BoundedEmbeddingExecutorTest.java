package com.yonagi.verse.modules.llm.infra.routing;

import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.EmbeddingOutcome;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.Status;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BoundedEmbeddingExecutorTest {

    @Test
    void cachesHotPathEmbeddingsBySha256WhileBootstrapBypassesCache() {
        AtomicInteger computeCount = new AtomicInteger();
        BoundedEmbeddingExecutor exec = new BoundedEmbeddingExecutor(
                (text, slot) -> {
                    computeCount.incrementAndGet();
                    return new float[]{1.0F, 0.0F};
                },
                () -> { },
                2, 2, 64, 10, "test-emb-cache-");
        try {
            // 引导期调用不写入也不读取热路径 LRU 缓存
            EmbeddingOutcome boot = exec.embedForBootstrap("锚点文本", 500L);
            assertEquals(Status.OK, boot.status());
            assertFalse(boot.cacheHit());
            assertEquals(1, computeCount.get());

            // 热路径首次未命中 -> 写入缓存；第二次直接命中缓存
            EmbeddingOutcome first = exec.embed("锚点文本", 500L);
            assertEquals(Status.OK, first.status());
            assertFalse(first.cacheHit());
            assertEquals(2, computeCount.get());

            EmbeddingOutcome second = exec.embed("锚点文本", 500L);
            assertEquals(Status.OK, second.status());
            assertTrue(second.cacheHit());
            assertEquals(2, computeCount.get());
        } finally {
            exec.close(500L);
        }
    }

    @Test
    void timeoutTriggersTerminateCallbackAndOverloadRejectsImmediately() throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicBoolean terminatedCalled = new AtomicBoolean(false);
        AtomicInteger queuedExecuted = new AtomicInteger(0);

        // 1 线程 + 1 队列：第 1 个占满工作线程，第 2 个排队并超时取消，第 3 个直接 OVERLOAD
        BoundedEmbeddingExecutor exec = new BoundedEmbeddingExecutor(
                (text, slot) -> {
                    if ("slow-1".equals(text)) {
                        assertTrue(slot.attachTerminateCallback(() -> terminatedCalled.set(true)));
                        started.countDown();
                        releaseWorker.await(3, TimeUnit.SECONDS);
                        return new float[]{1.0F};
                    }
                    queuedExecuted.incrementAndGet();
                    return new float[]{1.0F};
                },
                () -> { },
                1, 1, 0, 10, "test-emb-timeout-");
        try {
            AtomicReference<EmbeddingOutcome> firstOutcome = new AtomicReference<>();
            AtomicReference<EmbeddingOutcome> queuedOutcome = new AtomicReference<>();

            Thread t1 = new Thread(() -> firstOutcome.set(exec.embed("slow-1", 120L)));
            t1.start();
            assertTrue(started.await(2, TimeUnit.SECONDS));

            // 第 2 个进入队列并在 120ms 后超时取消；先通过队列计数确认其已入队，再发第 3 个确定性验证 OVERLOAD
            Thread t2 = new Thread(() -> queuedOutcome.set(exec.embed("queued-2", 120L)));
            t2.start();
            assertTrue(awaitQueuedCount(exec, 1, 2_000L), "第 2 个任务应确定性进入等待队列");

            EmbeddingOutcome third = exec.embed("overflow-3", 500L);
            assertEquals(Status.OVERLOAD, third.status(), "队列满载时第 3 个请求必须确定性立即返回 OVERLOAD");

            t1.join(2_000L);
            t2.join(2_000L);
            assertNotNull(firstOutcome.get());
            assertEquals(Status.TIMEOUT, firstOutcome.get().status());
            assertNotNull(queuedOutcome.get());
            assertEquals(Status.TIMEOUT, queuedOutcome.get().status(), "排队超时任务必须在主线程断言为 TIMEOUT");
            assertTrue(terminatedCalled.get(), "超时必须通过 CancellationSlot 触发协作早停回调");

            releaseWorker.countDown();
            assertTrue(awaitQueuedCount(exec, 0, 2_000L));
            assertEquals(0, queuedExecuted.get(), "已超时取消的排队任务绝不可再执行无效推理");
        } finally {
            releaseWorker.countDown();
            exec.close(500L);
        }
    }

    @Test
    void closeDefersSessionCloseUntilLastInFlightWorkerExitsPreventingNativeUseAfterFree()
            throws InterruptedException {
        CountDownLatch inNative = new CountDownLatch(1);
        CountDownLatch allowNativeExit = new CountDownLatch(1);
        CountDownLatch sessionClosedLatch = new CountDownLatch(1);
        AtomicInteger sessionCloseCount = new AtomicInteger(0);
        AtomicBoolean terminateNotified = new AtomicBoolean(false);

        BoundedEmbeddingExecutor exec = new BoundedEmbeddingExecutor(
                (text, slot) -> {
                    slot.attachTerminateCallback(() -> terminateNotified.set(true));
                    inNative.countDown();
                    // 模拟真实原生 C++ JNI 调用：忽略 Java Thread.interrupt() 直到原生侧自行退出。
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                    while (allowNativeExit.getCount() > 0 && System.nanoTime() < deadline) {
                        try {
                            allowNativeExit.await(20L, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException ignored) {
                            // 原生 JNI 不可被 Java interrupt 打断
                        }
                    }
                    return new float[]{1.0F};
                },
                () -> {
                    sessionCloseCount.incrementAndGet();
                    sessionClosedLatch.countDown();
                },
                1, 2, 0, 10, "test-emb-shutdown-");

        Thread caller = new Thread(() -> exec.embed("inflight", 5_000L));
        caller.start();
        assertTrue(inNative.await(2, TimeUnit.SECONDS));

        // 停机宽限期仅 30ms，此时工作线程仍在 native 内：严禁提前关闭 session！
        exec.close(30L);
        assertFalse(exec.isOpen());
        assertTrue(terminateNotified.get(), "@PreDestroy 必须向活跃在途推理发送终止信号");
        assertEquals(0, sessionCloseCount.get(), "inFlightCount > 0 时严禁跨线程提前关闭原生会话");

        // 新请求必须立刻返回 UNAVAILABLE
        EmbeddingOutcome rejected = exec.embed("after-close", 50L);
        assertEquals(Status.UNAVAILABLE, rejected.status());
        assertNotNull(rejected);

        // 放行在途工作线程退出：由末位工作线程恰好执行 1 次延迟关闭
        allowNativeExit.countDown();
        assertTrue(sessionClosedLatch.await(2, TimeUnit.SECONDS));
        caller.join(2000L);
        assertEquals(1, sessionCloseCount.get(), "原生会话必须且仅关闭 1 次");
        assertEquals(0, exec.inFlightCount());
    }

    @Test
    void lowRemainingBudgetAbandonOnWorkerClassifiesAsTimeoutNotError() throws InterruptedException {
        AtomicLong fakeClockNanos = new AtomicLong(0L);
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger queuedComputeCount = new AtomicInteger(0);

        BoundedEmbeddingExecutor exec = new BoundedEmbeddingExecutor(
                (text, slot) -> {
                    if ("occupy-worker".equals(text)) {
                        firstStarted.countDown();
                        releaseFirst.await(3, TimeUnit.SECONDS);
                        return new float[]{1.0F};
                    }
                    queuedComputeCount.incrementAndGet();
                    return new float[]{1.0F};
                },
                () -> { },
                1, 1, 0, 10, "test-emb-low-budget-", fakeClockNanos::get);
        try {
            Thread occupant = new Thread(() -> exec.embed("occupy-worker", 5_000L));
            occupant.start();
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS));

            // 排队任务预算 500ms（避免 future.get 真实墙钟误触发 TimeoutException），
            // 待其入队后将虚拟时钟推进至剩余 3ms（< 5ms 最小预算），再放行工作线程消费队列。
            AtomicReference<EmbeddingOutcome> queuedOutcome = new AtomicReference<>();
            Thread queuedCaller = new Thread(() -> queuedOutcome.set(exec.embed("queued-low-budget", 500L)));
            queuedCaller.start();
            assertTrue(awaitQueuedCount(exec, 1, 2_000L), "任务应先确定性进入等待队列");

            fakeClockNanos.set(TimeUnit.MILLISECONDS.toNanos(497L));
            releaseFirst.countDown();

            queuedCaller.join(2_000L);
            occupant.join(2_000L);
            assertNotNull(queuedOutcome.get());
            assertEquals(Status.TIMEOUT, queuedOutcome.get().status(),
                    "工作线程因排队后剩余预算 < 5ms 主动放弃时必须归类为 TIMEOUT 而非 ERROR");
            assertEquals(0, queuedComputeCount.get(), "剩余预算不足放弃的任务不得进入实际计算");
        } finally {
            releaseFirst.countDown();
            exec.close(500L);
        }
    }

    @Test
    void nullComputeVectorWithoutCancellationStillClassifiesAsError() {
        BoundedEmbeddingExecutor exec = new BoundedEmbeddingExecutor(
                (text, slot) -> null,
                () -> { },
                1, 1, 0, 10, "test-emb-null-error-");
        try {
            EmbeddingOutcome outcome = exec.embed("invalid-tensor", 500L);
            assertEquals(Status.ERROR, outcome.status());
        } finally {
            exec.close(500L);
        }
    }

    @Test
    void rethrowsVirtualMachineErrorWhileIsolatingLinkageError() {
        BoundedEmbeddingExecutor exec = new BoundedEmbeddingExecutor(
                (text, slot) -> {
                    if ("oom".equals(text)) {
                        throw new OutOfMemoryError("simulated jvm oom");
                    }
                    throw new UnsatisfiedLinkError("simulated native link error");
                },
                () -> { },
                1, 1, 0, 10, "test-emb-fatal-");
        try {
            assertThrows(OutOfMemoryError.class, () -> exec.embed("oom", 500L),
                    "规约 A-06 禁止吞掉致命 VirtualMachineError");
            EmbeddingOutcome linkErr = exec.embed("link-error", 500L);
            assertEquals(Status.ERROR, linkErr.status(),
                    "LinkageError 应继续作为推理异常隔离降级");
        } finally {
            exec.close(500L);
        }
    }

    @Test
    void closeCancelsQueuedTasksImmediatelyReturningUnavailableWithoutWaitingForTimeout()
            throws InterruptedException {
        CountDownLatch workerOccupied = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicReference<EmbeddingOutcome> queuedOutcome = new AtomicReference<>();

        BoundedEmbeddingExecutor exec = new BoundedEmbeddingExecutor(
                (text, slot) -> {
                    workerOccupied.countDown();
                    releaseWorker.await(5, TimeUnit.SECONDS);
                    return new float[]{1.0F};
                },
                () -> { },
                1, 1, 0, 10, "test-emb-close-wake-");
        try {
            Thread occupant = new Thread(() -> exec.embed("slow-in-flight", 5_000L));
            occupant.start();
            assertTrue(workerOccupied.await(2, TimeUnit.SECONDS));

            // 排队调用方拥有 5s 长超时（如启动引导期），close() 必须立刻取消并唤醒其返回 UNAVAILABLE
            long queuedStartNanos = System.nanoTime();
            Thread queuedCaller = new Thread(() -> queuedOutcome.set(exec.embed("queued-bootstrap", 5_000L)));
            queuedCaller.start();
            assertTrue(awaitQueuedCount(exec, 1, 2_000L));

            exec.close(50L);
            queuedCaller.join(1_500L);
            long wakeElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - queuedStartNanos);

            assertFalse(queuedCaller.isAlive(), "停机时排队调用方必须立即被唤醒，不得阻塞至完整超时");
            assertNotNull(queuedOutcome.get());
            assertEquals(Status.UNAVAILABLE, queuedOutcome.get().status(),
                    "停机取消的排队任务应归类为 UNAVAILABLE 而非 TIMEOUT");
            assertTrue(wakeElapsedMs < 1_500L, "唤醒耗时应远小于 5000ms 超时，实际=" + wakeElapsedMs + "ms");

            releaseWorker.countDown();
            occupant.join(2_000L);
        } finally {
            releaseWorker.countDown();
            exec.close(50L);
        }
    }

    private static boolean awaitQueuedCount(BoundedEmbeddingExecutor exec, int expected, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (exec.queuedCount() == expected) {
                return true;
            }
            Thread.sleep(2L);
        }
        return exec.queuedCount() == expected;
    }
}
