package com.yonagi.verse.modules.llm.infra.config;

import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.routing.DynamicStickinessPolicy;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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

    /** 本地语义复杂度分类器（ONNX + 锚点原型）参数。 */
    private Classifier classifier = new Classifier();

    /** Prompt Cache 感知动态会话粘性与 Responses 响应链强绑定参数。 */
    private Stickiness stickiness = new Stickiness();

    /** 转换为领域层纯值对象配置，保持领域层零 infra 依赖。 */
    public DynamicStickinessPolicy.Config toDynamicStickinessConfig() {
        Stickiness cfg = this.stickiness == null ? new Stickiness() : this.stickiness;
        Telemetry tel = this.telemetry == null ? new Telemetry() : this.telemetry;
        return new DynamicStickinessPolicy.Config(
                cfg.getMinCachePrefixTokens(),
                cfg.getSaturationPrefixTokens(),
                cfg.getPrefixCacheEfficiency(),
                cfg.getBaseBonus(),
                cfg.getMaxBonusCostFirst(),
                cfg.getMaxBonusBalanced(),
                cfg.getMaxBonusLatencyFirst(),
                cfg.getMaxBonusQualityFirst(),
                cfg.getMaxBonusCustomWeights(),
                cfg.getGlobalSlowRatio(),
                cfg.getStreamSlowFloorMs(),
                cfg.getSyncSlowFloorMs(),
                cfg.getSessionConsecutiveSlowThreshold(),
                tel.getMinLatencySamples());
    }

    /** 判断目标候选协议与供应商是否在出站透传 {@code prompt_cache_key} 白名单内。 */
    public boolean supportsPromptCacheKey(UpstreamProtocol protocol, String provider) {
        if (protocol != UpstreamProtocol.OPENAI_COMPAT && protocol != UpstreamProtocol.AZURE_OPENAI_V1) {
            return false;
        }
        if (provider == null || provider.isBlank()) {
            return false;
        }
        Stickiness cfg = this.stickiness == null ? new Stickiness() : this.stickiness;
        List<String> allowed = cfg.getPromptCacheKeySupportedProviders();
        if (allowed == null || allowed.isEmpty()) {
            return false;
        }
        String normalized = provider.trim().toLowerCase(Locale.ROOT);
        for (String item : allowed) {
            if (item != null && normalized.equals(item.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** 会话粘性运行模式（支持通过环境变量一键回退至原静态模式）。 */
    public enum StickinessMode {
        /** Prompt Cache 感知动态粘性 + 双层高延迟退避 + Redis Hash CAS 防并发覆写（默认）。 */
        DYNAMIC,
        /** 原静态 0.50 命中假设 + 固定加分 + v1 String 键模式（一键回退止损模式）。 */
        STATIC
    }

    /** 动态会话粘性、协议透传白名单与 Responses 强绑定配置。 */
    @Data
    public static class Stickiness {
        /** 软粘性运行模式：DYNAMIC（默认）或 STATIC（一键回退）。 */
        private StickinessMode mode = StickinessMode.DYNAMIC;
        /** 是否开启 Responses API {@code previous_response_id} 强绑定（默认 true）。 */
        private boolean responsesBindingEnabled = true;
        /** Responses 响应链绑定 Redis TTL（秒，默认 12 小时 / 43200s）。 */
        private long responsesBindingTtlSeconds = 43_200L;
        /** 允许在智能路由出站请求体原样透传 {@code prompt_cache_key} 的供应商白名单（小写匹配）。 */
        private List<String> promptCacheKeySupportedProviders = new ArrayList<>(List.of("openai", "azure"));
        /** 触发动态缓存红利评估的最小可复用历史前缀 Token 门槛。 */
        private long minCachePrefixTokens = 1_024L;
        /** 前缀长度因子达到饱和（1.0）的 Token 数。 */
        private long saturationPrefixTokens = 16_384L;
        /** 可复用前缀预期实际命中缓存的保守效率系数。 */
        private double prefixCacheEfficiency = 0.85D;
        /** 短对话或无缓存差价模型的基础连贯性偏置。 */
        private double baseBonus = 0.02D;
        /** COST_FIRST 策略下动态粘性加分封顶上限。 */
        private double maxBonusCostFirst = 0.18D;
        /** BALANCED 策略下动态粘性加分封顶上限。 */
        private double maxBonusBalanced = 0.12D;
        /** LATENCY_FIRST 策略下动态粘性加分封顶上限。 */
        private double maxBonusLatencyFirst = 0.10D;
        /** QUALITY_FIRST 策略下动态粘性加分封顶上限。 */
        private double maxBonusQualityFirst = 0.05D;
        /** 租户自定义四维权重生效时动态粘性加分封顶上限。 */
        private double maxBonusCustomWeights = 0.12D;
        /** 全局高延迟退避相对同池健康中位数的倍率门槛。 */
        private double globalSlowRatio = 2.0D;
        /** 流式首字慢判定绝对底线（毫秒）。 */
        private long streamSlowFloorMs = 2_500L;
        /** 非流式端到端慢判定绝对底线（毫秒）。 */
        private long syncSlowFloorMs = 8_000L;
        /** 单会话连续慢响应触发破粘退避的次数阈值。 */
        private int sessionConsecutiveSlowThreshold = 2;
    }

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

    /** 语义复杂度分类器运行模式。 */
    public enum ClassifierMode {
        /** 仅使用纯规则启发式分类器（默认，零原生库加载与零堆外内存）。 */
        HEURISTIC,
        /** 主链路沿用规则分类器，热路径异步旁路观测语义差异，Dry-Run 同步展示双跑对比。 */
        SHADOW_COMPARE,
        /** 正式启用结构硬地板 + ONNX 语义原型混合融合分类（异常/超时静默降级规则）。 */
        HYBRID
    }

    /** 向量池化方式。 */
    public enum EmbeddingPooling {
        /** 取 [CLS] 位置隐藏态（bge-small-zh-v1.5 官方默认）。 */
        CLS,
        /** 按 attention_mask 做均值池化（兼容部分多语言模型）。 */
        MEAN
    }

    /** 本地 ONNX 语义原型分类器配置。 */
    @Data
    public static class Classifier {
        /** 分类器模式：HEURISTIC / SHADOW_COMPARE / HYBRID。 */
        private ClassifierMode mode = ClassifierMode.HEURISTIC;
        /** 外部模型挂载目录（不入 Git），需包含模型文件与词表文件。 */
        private String modelDir = "";
        /** ONNX 模型文件名（位于 modelDir 内）。 */
        private String modelFile = "model_quantized.onnx";
        /** BERT WordPiece 词表文件名（位于 modelDir 内）。 */
        private String vocabFile = "vocab.txt";
        /** 可选外部语义锚点覆写文件路径；留空加载内置 classpath:llm-routing-anchors.yml。 */
        private String anchorsPath = "";
        /** 句子向量池化方式：CLS 或 MEAN。 */
        private EmbeddingPooling pooling = EmbeddingPooling.CLS;
        /** ONNX 最大序列长度（含 [CLS] 与 [SEP]）。 */
        private int maxSeqLength = 256;
        /** Head+Tail 截断保留的头部内容 Token 数（剩余预算保留尾部核心问句）。 */
        private int headTokens = 176;
        /** 单次 ONNX 会话内部算子线程数上限（启动期自动按 CPU 核数钳位）。 */
        private int intraOpThreads = 2;
        /** ONNX 并发推理工作线程上限。 */
        private int maxConcurrency = 2;
        /** ONNX 推理等待队列容量（保持极浅防队列头阻塞超时风暴）。 */
        private int queueCapacity = 2;
        /** 单次热路径推理硬超时（毫秒）。 */
        private long timeoutMs = 35L;
        /** 启动阶段锚点预编码总超时预算（毫秒）。 */
        private long bootstrapTimeoutMs = 5_000L;
        /** 停机等待在途 JNI 推理排空宽限期（毫秒）。 */
        private long shutdownGraceMs = 2_000L;
        /** Dry-Run 同步语义调用独立最大并发信号量（防止挤占线上流量）。 */
        private int dryRunMaxConcurrency = 1;
        /** SHADOW_COMPARE 异步观测单线程有界队列容量。 */
        private int shadowQueueCapacity = 64;
        /** 租户旁路影子评估（LlmRoutingShadowCoordinator）是否也执行 ONNX 分类，默认 false 防争抢热路径。 */
        private boolean applyInTenantShadow = false;
        /** 进程内 SHA-256 嵌入向量 LRU 缓存最大条目数（0 表示禁用）。 */
        private int embeddingCacheMaxSize = 512;
        /** 嵌入向量 LRU 缓存空闲过期分钟数。 */
        private int embeddingCacheExpireMinutes = 30;
        /** Top-K 语义锚点投票数量。 */
        private int topK = 5;
        /** Top-K 相似度 Softmax 温度系数（> 0）。 */
        private double softmaxTemperature = 0.10D;
        /** 语义最低相似度弃权门槛（经 bge-small-zh-v1.5 实测 20 条 OOD 基线 max=0.6296 标定为 0.64）。 */
        private double minSimilarity = 0.64D;
        /** 允许语义将规则基线向上提档的最低相似度门槛（严格高于 OOD 基线上界）。 */
        private double upgradeMinSimilarity = 0.65D;
        /** 允许语义向上提档的最低档位投票概率。 */
        private double upgradeMinProb = 0.45D;
        /** 允许语义向下调低 1 档的最低相似度门槛（需同时满足高概率与高 Margin）。 */
        private double downgradeMinSimilarity = 0.75D;
        /** 允许语义向下调低 1 档的最低档位投票概率。 */
        private double downgradeMinProb = 0.65D;
        /** 允许语义向下调低 1 档的前两名概率最小差值（Margin）。 */
        private double downgradeMinMargin = 0.15D;
        /** 允许语义覆写任务领域（GENERAL/CODING/REASONING）的最低相似度门槛。 */
        private double domainMinSimilarity = 0.65D;
        /** 允许语义覆写任务领域的最低领域投票概率。 */
        private double domainMinProb = 0.55D;
    }
}
