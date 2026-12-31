package com.yonagi.verse.modules.llm.infra.routing;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.EmbeddingOutcome;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort.Status;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * 纯 Java 有界并发嵌入调度器（无 JNI 依赖，支持独立确定性单测）。
 *
 * <p>严格落实 L3 方案 {@code INV-05} 与 {@code INV-06}：</p>
 * <ul>
 *     <li>固定小工作线程池 + 极浅有界队列 + {@code AbortPolicy}，队列满立刻返回 {@code OVERLOAD}；</li>
 *     <li>每次推理持有受 {@code runLock} 保护的 {@link CancellationSlot}，确保超时早停回调与工作线程
 *     {@code finally} 释放原生句柄之间绝对无 Use-After-Free 竞争；</li>
 *     <li>入场检查剩余超时预算（< 5ms 直接放弃）杜绝排队期级联超时风暴；</li>
 *     <li>停机时通过 {@code inFlightCount} 引用计数与 {@code closed} 实现 Dekker 不变量：
 *     仅当 {@code inFlightCount == 0} 时由关闭线程或最后一个退出的工作线程幂等执行一次 {@code onSessionClose}；</li>
 *     <li>进程内 Guava LRU 缓存使用 {@code SHA-256(text)} 作为键（不留存 Prompt 原文），引导期 {@code embedForBootstrap} 显式绕过缓存。</li>
 * </ul>
 */
@Slf4j
public final class BoundedEmbeddingExecutor {

    private static final long MIN_REMAINING_BUDGET_NANOS = TimeUnit.MILLISECONDS.toNanos(5L);

    private final ComputeTask computeTask;
    private final Runnable onSessionClose;
    private final LongSupplier nanoClock;
    private final ThreadPoolExecutor executor;
    private final Cache<String, float[]> embeddingCache;
    private final Set<CancellationSlot> activeSlots = ConcurrentHashMap.newKeySet();
    private final AtomicInteger inFlightCount = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean sessionClosed = new AtomicBoolean(false);

    public BoundedEmbeddingExecutor(ComputeTask computeTask,
                                    Runnable onSessionClose,
                                    int maxConcurrency,
                                    int queueCapacity,
                                    int cacheMaxSize,
                                    int cacheExpireMinutes,
                                    String threadPrefix) {
        this(computeTask, onSessionClose, maxConcurrency, queueCapacity,
                cacheMaxSize, cacheExpireMinutes, threadPrefix, System::nanoTime);
    }

    BoundedEmbeddingExecutor(ComputeTask computeTask,
                             Runnable onSessionClose,
                             int maxConcurrency,
                             int queueCapacity,
                             int cacheMaxSize,
                             int cacheExpireMinutes,
                             String threadPrefix,
                             LongSupplier nanoClock) {
        this.computeTask = computeTask;
        this.onSessionClose = onSessionClose == null ? () -> { } : onSessionClose;
        this.nanoClock = nanoClock == null ? System::nanoTime : nanoClock;
        int workers = Math.max(1, maxConcurrency);
        int queue = Math.max(1, queueCapacity);
        AtomicInteger seq = new AtomicInteger(1);
        String prefix = (threadPrefix == null || threadPrefix.isBlank()) ? "verse-route-onnx-" : threadPrefix;
        ThreadFactory factory = runnable -> {
            Thread t = new Thread(runnable, prefix + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        this.executor = new ThreadPoolExecutor(
                workers, workers, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue),
                factory,
                new ThreadPoolExecutor.AbortPolicy());
        this.embeddingCache = cacheMaxSize > 0
                ? CacheBuilder.newBuilder()
                .maximumSize(cacheMaxSize)
                .expireAfterAccess(Math.max(1, cacheExpireMinutes), TimeUnit.MINUTES)
                .build()
                : null;
    }

    /** 调度器是否仍处于活跃可用状态。 */
    public boolean isOpen() {
        return !closed.get();
    }

    /** 当前正在执行的推理数（供监控与单测断言）。 */
    public int inFlightCount() {
        return inFlightCount.get();
    }

    /** 当前等待队列中的任务数（供同包确定性单测同步）。 */
    int queuedCount() {
        return executor.getQueue().size();
    }

    /** 热路径嵌入计算（启用 SHA-256 有界 LRU 缓存）。 */
    public EmbeddingOutcome embed(String text, long timeoutMs) {
        return executeInternal(text, timeoutMs, true);
    }

    /** 启动引导期嵌入计算（显式绕过热路径 LRU 缓存）。 */
    public EmbeddingOutcome embedForBootstrap(String text, long timeoutMs) {
        return executeInternal(text, timeoutMs, false);
    }

    private EmbeddingOutcome executeInternal(String text, long timeoutMs, boolean useCache) {
        long startNanos = nanoClock.getAsLong();
        if (closed.get() || text == null || text.isBlank()) {
            return EmbeddingOutcome.failed(Status.UNAVAILABLE, elapsedMs(startNanos));
        }

        String cacheKey = null;
        if (useCache && embeddingCache != null) {
            cacheKey = sha256Hex(text);
            float[] cached = embeddingCache.getIfPresent(cacheKey);
            if (cached != null) {
                return EmbeddingOutcome.ok(cached, true, elapsedMs(startNanos));
            }
        }

        long safeTimeoutMs = Math.max(10L, timeoutMs);
        long deadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(safeTimeoutMs);
        CancellationSlot slot = new CancellationSlot(closed);

        Future<float[]> future;
        try {
            future = executor.submit(() -> runOnWorker(text, slot, deadlineNanos));
        } catch (RejectedExecutionException rejected) {
            return EmbeddingOutcome.failed(closed.get() ? Status.UNAVAILABLE : Status.OVERLOAD, elapsedMs(startNanos));
        }

        try {
            float[] vector = future.get(safeTimeoutMs, TimeUnit.MILLISECONDS);
            if (vector == null) {
                Status st = closed.get() ? Status.UNAVAILABLE
                        : slot.isCancelled() ? Status.TIMEOUT : Status.ERROR;
                return EmbeddingOutcome.failed(st, elapsedMs(startNanos));
            }
            if (useCache && embeddingCache != null && cacheKey != null) {
                embeddingCache.put(cacheKey, vector);
            }
            return EmbeddingOutcome.ok(vector, false, elapsedMs(startNanos));
        } catch (CancellationException cancelled) {
            return EmbeddingOutcome.failed(closed.get() ? Status.UNAVAILABLE : Status.TIMEOUT, elapsedMs(startNanos));
        } catch (TimeoutException timeout) {
            future.cancel(false);
            slot.cancelAndTerminate();
            return EmbeddingOutcome.failed(closed.get() ? Status.UNAVAILABLE : Status.TIMEOUT, elapsedMs(startNanos));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            future.cancel(false);
            slot.cancelAndTerminate();
            return EmbeddingOutcome.failed(closed.get() ? Status.UNAVAILABLE : Status.TIMEOUT, elapsedMs(startNanos));
        } catch (ExecutionException execEx) {
            Throwable cause = execEx.getCause();
            // 严格遵守规约 A-06：不得吞掉致命 JVM VirtualMachineError（OOM / StackOverflowError 等）；
            // LinkageError（如原生 ONNX 库加载失败）继续按推理错误降级。
            if (cause instanceof VirtualMachineError vmError) {
                throw vmError;
            }
            if (closed.get()) {
                return EmbeddingOutcome.failed(Status.UNAVAILABLE, elapsedMs(startNanos));
            }
            log.debug("[llm-routing-semantic] 嵌入推理执行异常: {}", cause == null
                    ? execEx.getClass().getSimpleName() : cause.getClass().getSimpleName());
            return EmbeddingOutcome.failed(Status.ERROR, elapsedMs(startNanos));
        }
    }

    private float[] runOnWorker(String text, CancellationSlot slot, long deadlineNanos) throws Exception {
        // 入场前检查关闭、超时取消与最小剩余预算（< 5ms 立刻放弃并标记取消，避免排队拥塞误报为 ERROR）。
        if (closed.get() || slot.isCancelled()) {
            return null;
        }
        if ((deadlineNanos - nanoClock.getAsLong()) < MIN_REMAINING_BUDGET_NANOS) {
            slot.cancelAndTerminate();
            return null;
        }
        inFlightCount.incrementAndGet();
        if (closed.get()) {
            releaseInFlightAndMaybeClose();
            return null;
        }
        // 必须在进入 native 与检查 closed 之前注册活跃句柄，确保 @PreDestroy 遍历不漏发终止信号（FINDING-11）。
        activeSlots.add(slot);
        try {
            if (closed.get() || slot.isCancelled()) {
                return null;
            }
            return computeTask.compute(text, slot);
        } finally {
            activeSlots.remove(slot);
            slot.markFinishedAndDetach();
            releaseInFlightAndMaybeClose();
        }
    }

    /**
     * 优雅停机：拒绝新任务、立刻清空排队任务、向所有在途推理发送协作终止信号，
     * 仅在 {@code inFlightCount == 0} 时执行一次 {@code onSessionClose}；
     * 若超宽限期仍有在途推理，延迟至最后一个退出的工作线程执行关闭，彻底杜绝跨线程释放原生句柄。
     */
    public void close(long shutdownGraceMs) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        List<Runnable> drained = executor.shutdownNow();
        for (Runnable pending : drained) {
            if (pending instanceof Future<?> pendingFuture) {
                pendingFuture.cancel(false);
            }
        }
        for (CancellationSlot slot : activeSlots) {
            slot.cancelAndTerminate();
        }
        long grace = Math.max(0L, shutdownGraceMs);
        if (grace > 0L) {
            try {
                executor.awaitTermination(grace, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (inFlightCount.get() == 0) {
            closeSessionOnce();
        } else {
            log.warn("[llm-routing-semantic] 停机宽限期 {}ms 内仍有 {} 个在途推理未返回，已转为末位工作线程延迟关闭原生会话",
                    grace, inFlightCount.get());
        }
    }

    private void releaseInFlightAndMaybeClose() {
        if (inFlightCount.decrementAndGet() == 0 && closed.get()) {
            closeSessionOnce();
        }
    }

    private void closeSessionOnce() {
        if (sessionClosed.compareAndSet(false, true)) {
            try {
                onSessionClose.run();
            } catch (RuntimeException e) {
                log.warn("[llm-routing-semantic] 关闭嵌入会话异常", e);
            }
        }
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nanoClock.getAsLong() - startNanos));
    }

    static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 单次嵌入计算执行函数。 */
    @FunctionalInterface
    public interface ComputeTask {
        /**
         * 执行单次嵌入计算。
         *
         * @param text 待编码文本
         * @param slot 线程安全取消槽位（用于绑定/解绑原生终止回调）
         * @return L2 归一化只读向量（中止时可返回 {@code null}）
         * @throws Exception 计算异常
         */
        float[] compute(String text, CancellationSlot slot) throws Exception;
    }

    /**
     * 受私有锁保护的单次推理取消句柄（保障超时线程触发原生终止与工作线程释放原生资源的互斥安全）。
     */
    public static final class CancellationSlot {

        private final Object lock = new Object();
        private final AtomicBoolean engineClosed;
        private volatile boolean cancelled;
        private boolean finished;
        private Runnable terminateCallback;

        CancellationSlot(AtomicBoolean engineClosed) {
            this.engineClosed = engineClosed;
        }

        public boolean isCancelled() {
            return cancelled || engineClosed.get();
        }

        /**
         * 在锁内挂载原生早停回调；若此刻已取消或引擎已关闭则返回 {@code false}，调用方不得进入原生推理。
         */
        public boolean attachTerminateCallback(Runnable callback) {
            synchronized (lock) {
                if (cancelled || finished || engineClosed.get()) {
                    return false;
                }
                this.terminateCallback = callback;
                return true;
            }
        }

        /**
         * 在工作线程释放原生句柄（如 {@code RunOptions.close()}）<strong>之前</strong>调用，确保锁内清空引用并置位完成。
         */
        public void markFinishedAndDetach() {
            synchronized (lock) {
                this.finished = true;
                this.terminateCallback = null;
            }
        }

        /**
         * 调用线程超时或停机时触发：在锁内仅当未完成且回调非空时执行早停通知。
         */
        public void cancelAndTerminate() {
            synchronized (lock) {
                this.cancelled = true;
                if (!finished && terminateCallback != null) {
                    try {
                        terminateCallback.run();
                    } catch (RuntimeException ignored) {
                        // 协作早停为尽力通知，异常不影响调用方超时降级。
                    }
                }
            }
        }
    }
}
