package com.yonagi.verse.common.config;

import com.yonagi.verse.common.web.FatalErrors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 平台级定时任务调度器隔离配置。
 *
 * <p>按快慢负载将高频中继/派发任务与重型聚合/清理任务彻底隔离，同时保留
 * {@code taskScheduler} 作为 Spring 默认兜底调度器，防止漏配任务退回单线程或误借
 * {@code skillLeaseScheduler}。</p>
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(SchedulingProperties.class)
public class SchedulingConfig {

    /** 高频实时中继、告警投递、缓存栅栏恢复与轻量任务分派调度器名称。 */
    public static final String RELAY_SCHEDULER = "relayTaskScheduler";

    /** 低频周期恢复、清理、S3 孤儿扫描与重型统计聚合调度器名称。 */
    public static final String MAINTENANCE_SCHEDULER = "maintenanceTaskScheduler";

    /** Spring 默认兜底调度器名称。 */
    public static final String DEFAULT_SCHEDULER = "taskScheduler";

    @Bean(name = RELAY_SCHEDULER)
    public ThreadPoolTaskScheduler relayTaskScheduler(SchedulingProperties properties) {
        return createScheduler(RELAY_SCHEDULER, properties.getRelayPoolSize(),
                "verse-relay-", properties.getAwaitTerminationSeconds());
    }

    @Bean(name = MAINTENANCE_SCHEDULER)
    public ThreadPoolTaskScheduler maintenanceTaskScheduler(SchedulingProperties properties) {
        return createScheduler(MAINTENANCE_SCHEDULER, properties.getMaintenancePoolSize(),
                "verse-maint-", properties.getAwaitTerminationSeconds());
    }

    @Bean(name = DEFAULT_SCHEDULER)
    public ThreadPoolTaskScheduler taskScheduler(SchedulingProperties properties) {
        return createScheduler(DEFAULT_SCHEDULER, properties.getDefaultPoolSize(),
                "verse-task-", properties.getAwaitTerminationSeconds());
    }

    private ThreadPoolTaskScheduler createScheduler(String schedulerName,
                                                    int poolSize,
                                                    String threadNamePrefix,
                                                    int awaitTerminationSeconds) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(poolSize);
        scheduler.setThreadNamePrefix(threadNamePrefix);
        scheduler.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.setAwaitTerminationSeconds(awaitTerminationSeconds);
        scheduler.setErrorHandler(throwable -> {
            FatalErrors.rethrowIfFatal(throwable);
            log.error("定时任务执行异常: scheduler={}, type={}",
                    schedulerName, throwable.getClass().getSimpleName(), throwable);
        });
        return scheduler;
    }
}
