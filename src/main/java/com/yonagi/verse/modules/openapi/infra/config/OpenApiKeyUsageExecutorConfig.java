package com.yonagi.verse.modules.openapi.infra.config;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * OpenAPI 密钥最近使用时间/来源 IP 异步回写的独立有界线程池配置。
 */
@Slf4j
@Configuration
public class OpenApiKeyUsageExecutorConfig {

    private static final String METRIC_DROP = "verse.openapi.usage.drop.total";
    private static final long WARN_INTERVAL_MS = 30_000L;

    @Bean("openApiKeyUsageExecutor")
    public ThreadPoolTaskExecutor openApiKeyUsageExecutor(ObjectProvider<MeterRegistry> meterRegistryProvider) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(1024);
        executor.setThreadNamePrefix("openapi-key-usage-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(5);
        executor.setRejectedExecutionHandler(new DroppingMetricsHandler(meterRegistryProvider.getIfAvailable()));
        executor.initialize();
        return executor;
    }

    /**
     * 队列打满时安全丢弃弱依赖遥测任务，同时递增监控指标并按 30 秒间隔限频告警。
     */
    static final class DroppingMetricsHandler implements RejectedExecutionHandler {

        private final MeterRegistry meterRegistry;
        private final AtomicLong lastWarnEpochMs = new AtomicLong(0L);

        DroppingMetricsHandler(MeterRegistry meterRegistry) {
            this.meterRegistry = meterRegistry;
        }

        @Override
        public void rejectedExecution(Runnable runnable, ThreadPoolExecutor executor) {
            if (meterRegistry != null) {
                meterRegistry.counter(METRIC_DROP).increment();
            }
            long now = System.currentTimeMillis();
            long prev = lastWarnEpochMs.get();
            if (now - prev >= WARN_INTERVAL_MS && lastWarnEpochMs.compareAndSet(prev, now)) {
                log.warn("[openapi-key] 最近使用遥测队列已满，已丢弃弱依赖回写任务: queueSize={}, activeCount={}",
                        executor.getQueue().size(), executor.getActiveCount());
            }
        }
    }
}
