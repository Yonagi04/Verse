package com.yonagi.verse.modules.llm.infra.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 智能模型路由平台级开关与运行参数配置。
 */
@Data
@Component
@ConfigurationProperties(prefix = "verse.llm.routing")
public class LlmRoutingProperties {

    /** 全局智能路由总开关（紧急回滚时置为 false）。 */
    private boolean enabled = true;

    /** 标准版及以上租户无显式策略记录时默认是否启用（OPEN-02 已确认默认 true）。 */
    private boolean defaultEnabledForPaidTenants = true;

    /** 默认会话粘性加分（0.0~0.5，对应 Prompt Cache 命中红利）。 */
    private double stickinessBonus = 0.12D;

    /** 触发保守升档的分类置信度下限。 */
    private double lowConfidenceEscalationThreshold = 0.65D;

    /** 上下文窗口安全保留比例（仅使用窗口的 92% 防估算误差溢出）。 */
    private double contextWindowSafetyRatio = 0.92D;

    /** 运行时遥测参数。 */
    private Telemetry telemetry = new Telemetry();

    /** 影子模式参数。 */
    private Shadow shadow = new Shadow();

    /** 运行时遥测同步与冷却配置。 */
    @Data
    public static class Telemetry {
        /** EWMA 平滑系数（0 < alpha <= 1）。 */
        private double ewmaAlpha = 0.2D;
        /** 延迟实时样本生效所需的最小调用次数。 */
        private int minLatencySamples = 3;
        /** 统计窗口时长（秒）。 */
        private int windowSeconds = 300;
        /** Redis Hash 键过期时间（秒）。 */
        private int redisTtlSeconds = 300;
        /** 后台同步调度间隔（毫秒）。 */
        private long syncDelayMs = 3000L;
        /** 单次同步最多刷新的活跃服务数上限。 */
        private int syncBatchLimit = 500;
        /** 本地遥测与远端快照缓存最大跟踪服务数上限。 */
        private int maxTrackedServices = 10_000;
        /** 上游 429 被动冷却时长（秒）。 */
        private int rateLimitCooldownSeconds = 20;
        /** 上游 401/403 凭证异常冷却时长（秒）。 */
        private int authFailureCooldownSeconds = 60;
        /** 连续 5xx 失败触发短暂冷却的阈值次数。 */
        private int consecutiveServerErrorThreshold = 3;
        /** 连续 5xx 冷却时长（秒）。 */
        private int serverErrorCooldownSeconds = 15;
        /** 冷却恢复后的渐进爬坡窗口（秒）。 */
        private int recoveryRampSeconds = 60;
    }

    /** 影子模式资源隔离配置。 */
    @Data
    public static class Shadow {
        /** 影子评估采样率（0.0~1.0，默认 10% 采样）。 */
        private double sampleRate = 0.10D;
        /** 影子异步线程池核心线程数。 */
        private int corePoolSize = 1;
        /** 影子异步线程池最大线程数。 */
        private int maxPoolSize = 2;
        /** 影子异步任务有界队列容量。 */
        private int queueCapacity = 128;
        /** 内存影子租户集合刷新间隔（毫秒）。 */
        private long tenantRefreshDelayMs = 10000L;
        /** 单次最多加载的影子租户数量上限。 */
        private int maxTrackedTenants = 500;
    }
}
