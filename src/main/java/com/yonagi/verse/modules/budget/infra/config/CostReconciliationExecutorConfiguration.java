package com.yonagi.verse.modules.budget.infra.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.concurrent.ThreadPoolExecutor;

/** 成本对账专用调度、发现与发件线程池配置；平台全局调度器统一由 common.config.SchedulingConfig 管理。 */
@Configuration
public class CostReconciliationExecutorConfiguration {
    @Bean
    public ThreadPoolTaskExecutor costReconciliationExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("verse-reconciliation-discovery-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(10);
        return executor;
    }

    @Bean
    public ThreadPoolTaskScheduler costReconciliationTaskScheduler() {
        return scheduler(1, "verse-reconciliation-trigger-");
    }

    @Bean
    public ThreadPoolTaskScheduler costReconciliationRelayScheduler() {
        return scheduler(1, "verse-reconciliation-relay-");
    }

    private ThreadPoolTaskScheduler scheduler(int threads, String prefix) {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(threads);
        scheduler.setThreadNamePrefix(prefix);
        scheduler.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }
}
