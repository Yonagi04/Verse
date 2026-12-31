package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 本地语义向量嵌入领域端口（隔离 {@code domain.routing} 与底层 ONNX Runtime 基础设施）。
 *
 * <p>约定：用户输入与锚点统一执行无指令对称编码，返回的 {@code float[]} 为 L2 归一化只读向量，
 * 调用方严禁就地修改数组元素。</p>
 */
public interface SemanticEmbeddingPort {

    /**
     * 嵌入引擎是否已完成初始化并处于可用态。
     */
    boolean isReady();

    /**
     * 热路径有界嵌入计算（可命中进程内 SHA-256 有界 LRU 缓存，受超时与并发保护）。
     *
     * @param text      净化后的语义输入文本
     * @param timeoutMs 单次推理超时预算（毫秒）
     * @return 含状态码、归一化只读向量（成功时非空）、缓存命中标记与耗时的执行结果
     */
    EmbeddingOutcome embed(String text, long timeoutMs);

    /**
     * 启动引导期专用嵌入计算（绕过热路径 LRU 缓存并受启动总预算的剩余时间约束，用于一次性预编码语义锚点）。
     *
     * @param text      锚点文本
     * @param timeoutMs 本次调用可用剩余超时预算（毫秒）
     * @return 执行结果
     */
    EmbeddingOutcome embedForBootstrap(String text, long timeoutMs);

    /** 嵌入计算执行状态。 */
    enum Status {
        /** 推理成功并返回有效 L2 归一化向量。 */
        OK,
        /** 引擎未启用、模型缺失或已关闭。 */
        UNAVAILABLE,
        /** 推理并发队列满载立即拒绝。 */
        OVERLOAD,
        /** 超过单次超时预算。 */
        TIMEOUT,
        /** 推理运行时异常或输出张量校验失败。 */
        ERROR
    }

    /** 嵌入计算结果快照。 */
    record EmbeddingOutcome(
            /** 执行状态。 */
            Status status,
            /** L2 归一化只读嵌入向量（仅 {@code status == OK} 时非空；调用方严禁修改）。 */
            float[] vector,
            /** 是否命中进程内 LRU 缓存。 */
            boolean cacheHit,
            /** 本次嵌入耗时（毫秒）。 */
            long latencyMs) {

        public static EmbeddingOutcome ok(float[] vector, boolean cacheHit, long latencyMs) {
            return new EmbeddingOutcome(Status.OK, vector, cacheHit, Math.max(0L, latencyMs));
        }

        public static EmbeddingOutcome failed(Status status, long latencyMs) {
            return new EmbeddingOutcome(status, null, false, Math.max(0L, latencyMs));
        }
    }
}
