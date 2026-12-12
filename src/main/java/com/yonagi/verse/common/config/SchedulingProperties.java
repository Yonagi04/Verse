package com.yonagi.verse.common.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * 平台级定时调度线程池容量与停机等待配置。
 *
 * <p>默认容量严格匹配生产 Hikari 连接池上限（10），并在 {@code application-dev.yml} 中针对
 * 本地 5 连接池做降配，防止后台定时任务反向耗尽数据库连接。</p>
 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "verse.scheduling")
public class SchedulingProperties {

    /** 高频实时中继与轻量分派调度池线程数（消息、Outbox、预警、缓存栅栏、导入分派）。 */
    @Min(1)
    @Max(32)
    private int relayPoolSize = 3;

    /** 低频周期恢复、清理、S3 孤儿扫描与重型统计聚合调度池线程数。 */
    @Min(1)
    @Max(16)
    private int maintenancePoolSize = 2;

    /** 未显式声明 scheduler 的默认兜底调度池线程数。 */
    @Min(1)
    @Max(16)
    private int defaultPoolSize = 1;

    /** 停机时等待调度器终止的最长秒数。 */
    @Min(1)
    @Max(120)
    private int awaitTerminationSeconds = 10;
}
