package com.yonagi.verse.modules.llm.infra.routing;

import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.EmbeddingOutcome;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.Status;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
            Thread t1 = new Thread(() -> exec.embed("slow-1", 50L));
            t1.start();
            assertTrue(started.await(2, TimeUnit.SECONDS));

            // 第 2 个进入队列并在 20ms 后超时取消
            Thread t2 = new Thread(() -> {
                EmbeddingOutcome queued = exec.embed("queued-2", 20L);
                assertEquals(Status.TIMEOUT, queued.status());
            });
            t2.start();
            // 给 t2 短暂时间入队后发第 3 个验证队列满 OVERLOAD
            Thread.sleep(5L);
            EmbeddingOutcome third = exec.embed("overflow-3", 50L);
            assertTrue(third.status() == Status.OVERLOAD || third.status() == Status.TIMEOUT);

            t1.join(2000L);
            t2.join(2000L);
            assertTrue(terminatedCalled.get(), "超时必须通过 CancellationSlot 触发协作早停回调");

            releaseWorker.countDown();
            Thread.sleep(50L);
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
}
