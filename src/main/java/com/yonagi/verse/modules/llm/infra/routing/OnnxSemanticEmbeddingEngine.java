package com.yonagi.verse.modules.llm.infra.routing;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.yonagi.verse.modules.llm.domain.routing.BertWordPieceTokenizer;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort;
import com.yonagi.verse.modules.llm.domain.routing.SemanticPrototypeScorer;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties.ClassifierMode;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties.EmbeddingPooling;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 本地 ONNX Runtime 语义向量推理引擎（适配 {@code BAAI/bge-small-zh-v1.5} INT8 无指令对称编码）。
 *
 * <p>核心安全约束：</p>
 * <ul>
 *     <li>构造器严禁任何文件/JNI 副作用，所有模型加载、校验与预热均在 {@link #initialize()}（{@code @PostConstruct}）完成；</li>
 *     <li>{@code mode == HEURISTIC} 时不触碰 {@code ai.onnxruntime} 任何类，零原生库加载、零线程、零堆外内存；</li>
 *     <li>启动捕获 {@code Exception | LinkageError}（覆盖 {@code UnsatisfiedLinkError}/{@code ExceptionInInitializerError}/
 *     {@code NoClassDefFoundError}），缺失或异常时静默置 {@code ready=false} 降级回启发式规则；</li>
 *     <li>按 {@code session.getInputNames()} 动态决定是否构造 {@code token_type_ids}，并在工作线程内严格顺序释放
 *     {@code RunOptions}、{@code OnnxTensor} 与 {@code OrtSession.Result}，杜绝原生 Use-After-Free。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OnnxSemanticEmbeddingEngine implements SemanticEmbeddingPort {

    private static final long MAX_MODEL_FILE_BYTES = 256L * 1024L * 1024L;
    private static final long MAX_VOCAB_FILE_BYTES = 5L * 1024L * 1024L;
    private static final String WARMUP_TEXT = "你好，请介绍一下你自己";

    private final LlmRoutingProperties properties;

    private volatile boolean ready;
    private volatile int embeddingDim;
    private volatile BoundedEmbeddingExecutor boundedExecutor;

    @PostConstruct
    public void initialize() {
        LlmRoutingProperties.Classifier cfg = properties.getClassifier();
        if (cfg == null || cfg.getMode() == null || cfg.getMode() == ClassifierMode.HEURISTIC) {
            this.ready = false;
            return;
        }
        String modelDirRaw = cfg.getModelDir();
        if (modelDirRaw == null || modelDirRaw.isBlank()) {
            log.warn("[llm-routing-semantic] classifier.mode={} 但未配置 model-dir，将静默降级回启发式规则分类器",
                    cfg.getMode());
            this.ready = false;
            return;
        }

        OrtSession session = null;
        try {
            Path baseDir = Path.of(modelDirRaw.trim()).toAbsolutePath().normalize();
            if (!Files.isDirectory(baseDir)) {
                log.warn("[llm-routing-semantic] 外部模型目录不存在或非目录: {}，降级回启发式规则", baseDir);
                return;
            }
            Path modelPath = resolveContainedRegularFile(baseDir, cfg.getModelFile(), MAX_MODEL_FILE_BYTES, "模型文件");
            Path vocabPath = resolveContainedRegularFile(baseDir, cfg.getVocabFile(), MAX_VOCAB_FILE_BYTES, "词表文件");
            if (modelPath == null || vocabPath == null) {
                return;
            }

            long startMs = System.currentTimeMillis();
            BertWordPieceTokenizer tokenizer = BertWordPieceTokenizer.fromVocabFile(vocabPath);

            int maxConcurrency = Math.max(1, cfg.getMaxConcurrency());
            int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
            int effectiveIntraOp = Math.max(1, Math.min(cfg.getIntraOpThreads(), Math.max(1, cpus / maxConcurrency)));

            // OrtEnvironment 为进程级单例（1.11+ close 为 no-op，由 ONNX Runtime JVM Shutdown Hook 清理）。
            OrtEnvironment env = OrtEnvironment.getEnvironment();
            try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
                options.setIntraOpNumThreads(effectiveIntraOp);
                options.setInterOpNumThreads(1);
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
                session = env.createSession(modelPath.toString(), options);
            }

            Set<String> inputNames = session.getInputNames();
            if (!inputNames.contains("input_ids") || !inputNames.contains("attention_mask")) {
                log.warn("[llm-routing-semantic] ONNX 模型缺少必需输入 input_ids / attention_mask，实际输入={}，降级回规则",
                        inputNames);
                closeSessionQuietly(session);
                return;
            }
            boolean requiresTokenTypeIds = inputNames.contains("token_type_ids");
            int maxSeqLength = Math.max(16, Math.min(512, cfg.getMaxSeqLength()));
            int headTokens = Math.max(8, Math.min(cfg.getHeadTokens(), maxSeqLength - 4));
            EmbeddingPooling pooling = cfg.getPooling() == null ? EmbeddingPooling.CLS : cfg.getPooling();

            // 执行 1 次预热推理并核验输出张量 rank、固定维度与有限数。
            OrtSession finalSession = session;
            float[] warmupVec = runInference(
                    env, finalSession, tokenizer, WARMUP_TEXT, maxSeqLength, headTokens,
                    pooling, requiresTokenTypeIds, false, null);
            if (warmupVec == null || warmupVec.length == 0) {
                log.warn("[llm-routing-semantic] ONNX 预热推理输出向量无效，降级回启发式规则");
                closeSessionQuietly(session);
                return;
            }
            int expectedDim = warmupVec.length;

            BoundedEmbeddingExecutor exec = new BoundedEmbeddingExecutor(
                    (text, slot) -> {
                        float[] vec = runInference(env, finalSession, tokenizer, text, maxSeqLength, headTokens,
                                pooling, requiresTokenTypeIds, true, slot);
                        if (vec == null || vec.length != expectedDim) {
                            return null;
                        }
                        return vec;
                    },
                    () -> closeSessionQuietly(finalSession),
                    maxConcurrency,
                    Math.max(1, cfg.getQueueCapacity()),
                    Math.max(0, cfg.getEmbeddingCacheMaxSize()),
                    Math.max(1, cfg.getEmbeddingCacheExpireMinutes()),
                    "verse-route-onnx-");

            this.embeddingDim = expectedDim;
            this.boundedExecutor = exec;
            this.ready = true;
            log.info("[llm-routing-semantic] 本地 ONNX 语义引擎加载完成: mode={}, model={}, vocabSize={}, dim={}, "
                            + "pooling={}, maxSeq={}, workers={}, intraOp={}, elapsedMs={}",
                    cfg.getMode(), modelPath.getFileName(), tokenizer.vocabSize(), expectedDim,
                    pooling, maxSeqLength, maxConcurrency, effectiveIntraOp, System.currentTimeMillis() - startMs);
        } catch (Exception | LinkageError e) {
            closeSessionQuietly(session);
            this.ready = false;
            log.warn("[llm-routing-semantic] 本地 ONNX 语义引擎加载失败（已静默降级回启发式规则）: {}: {}",
                    e.getClass().getSimpleName(), e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        this.ready = false;
        BoundedEmbeddingExecutor exec = this.boundedExecutor;
        if (exec != null) {
            long graceMs = properties.getClassifier() == null
                    ? 2_000L : properties.getClassifier().getShutdownGraceMs();
            exec.close(graceMs);
        }
    }

    @Override
    public boolean isReady() {
        BoundedEmbeddingExecutor exec = this.boundedExecutor;
        return ready && exec != null && exec.isOpen();
    }

    /** 返回加载成功的嵌入向量维度（未就绪返回 0）。 */
    public int embeddingDim() {
        return embeddingDim;
    }

    @Override
    public EmbeddingOutcome embed(String text, long timeoutMs) {
        BoundedEmbeddingExecutor exec = this.boundedExecutor;
        if (!ready || exec == null || !exec.isOpen()) {
            return EmbeddingOutcome.failed(Status.UNAVAILABLE, 0L);
        }
        return exec.embed(text, timeoutMs);
    }

    @Override
    public EmbeddingOutcome embedForBootstrap(String text, long timeoutMs) {
        BoundedEmbeddingExecutor exec = this.boundedExecutor;
        if (!ready || exec == null || !exec.isOpen()) {
            return EmbeddingOutcome.failed(Status.UNAVAILABLE, 0L);
        }
        return exec.embedForBootstrap(text, timeoutMs);
    }

    private float[] runInference(OrtEnvironment env,
                                 OrtSession session,
                                 BertWordPieceTokenizer tokenizer,
                                 String text,
                                 int maxSeqLength,
                                 int headTokens,
                                 EmbeddingPooling pooling,
                                 boolean requiresTokenTypeIds,
                                 boolean headTail,
                                 BoundedEmbeddingExecutor.CancellationSlot slot) throws OrtException {
        BertWordPieceTokenizer.TokenizedInput encoded = headTail
                ? tokenizer.tokenizeHeadTail(text, maxSeqLength, headTokens)
                : tokenizer.tokenizeHead(text, maxSeqLength);
        long[] inputIds = encoded.inputIds();
        long[] attentionMask = encoded.attentionMask();
        long[] tokenTypeIds = encoded.tokenTypeIds();
        long[] shape = new long[]{1L, inputIds.length};

        OrtSession.RunOptions runOptions = new OrtSession.RunOptions();
        try {
            if (slot != null && !slot.attachTerminateCallback(() -> {
                try {
                    runOptions.setTerminate(true);
                } catch (OrtException ignored) {
                    // 协作早停通知失败不影响调用线程立即降级。
                }
            })) {
                return null;
            }
            try (OnnxTensor idsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), shape);
                 OnnxTensor maskTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(attentionMask), shape);
                 OnnxTensor typeTensor = requiresTokenTypeIds
                         ? OnnxTensor.createTensor(env, LongBuffer.wrap(tokenTypeIds), shape)
                         : null) {
                Map<String, OnnxTensor> inputs = new HashMap<>(4);
                inputs.put("input_ids", idsTensor);
                inputs.put("attention_mask", maskTensor);
                if (typeTensor != null) {
                    inputs.put("token_type_ids", typeTensor);
                }
                try (OrtSession.Result result = session.run(inputs, runOptions)) {
                    if (slot != null && slot.isCancelled()) {
                        return null;
                    }
                    return extractNormalizedEmbedding(result, attentionMask, pooling);
                }
            }
        } finally {
            // 关键不变量（INV-05）：必须先在锁内解绑回调并置 finished=true，再释放 RunOptions 原生内存！
            if (slot != null) {
                slot.markFinishedAndDetach();
            }
            try {
                runOptions.close();
            } catch (RuntimeException ignored) {
                // 释放异常不影响主流程
            }
        }
    }

    private float[] extractNormalizedEmbedding(OrtSession.Result result,
                                               long[] attentionMask,
                                               EmbeddingPooling pooling) throws OrtException {
        Optional<OnnxValue> outputOpt = result.get("last_hidden_state");
        OnnxValue output = outputOpt.orElseGet(() -> result.size() > 0 ? result.get(0) : null);
        if (output == null) {
            return null;
        }
        Object rawValue = output.getValue();
        float[] pooled = null;
        if (rawValue instanceof float[][][] hidden3d) {
            if (hidden3d.length == 0 || hidden3d[0].length == 0) {
                return null;
            }
            float[][] seq = hidden3d[0];
            if (pooling == EmbeddingPooling.MEAN) {
                pooled = meanPool(seq, attentionMask);
            } else {
                // BGE-small-zh-v1.5 官方 CLS pooling：取 index 0 隐藏态
                pooled = seq[0];
            }
        } else if (rawValue instanceof float[][] hidden2d) {
            if (hidden2d.length == 0 || hidden2d[0].length == 0) {
                return null;
            }
            pooled = hidden2d[0];
        }
        return SemanticPrototypeScorer.l2Normalize(pooled);
    }

    private static float[] meanPool(float[][] seq, long[] attentionMask) {
        int dim = seq[0].length;
        double[] acc = new double[dim];
        int active = 0;
        int limit = Math.min(seq.length, attentionMask.length);
        for (int t = 0; t < limit; t++) {
            if (attentionMask[t] <= 0L) {
                continue;
            }
            float[] tokenVec = seq[t];
            if (tokenVec.length != dim) {
                return null;
            }
            for (int d = 0; d < dim; d++) {
                acc[d] += tokenVec[d];
            }
            active++;
        }
        if (active == 0) {
            return null;
        }
        float[] avg = new float[dim];
        for (int d = 0; d < dim; d++) {
            avg[d] = (float) (acc[d] / active);
        }
        return avg;
    }

    private Path resolveContainedRegularFile(Path baseDir, String fileName, long maxBytes, String label) {
        if (fileName == null || fileName.isBlank()) {
            log.warn("[llm-routing-semantic] 未配置{}文件名，降级回启发式规则", label);
            return null;
        }
        Path candidate = baseDir.resolve(fileName.trim()).normalize();
        if (!candidate.startsWith(baseDir)) {
            log.warn("[llm-routing-semantic] {}路径越出模型目录边界: {}，拒绝加载并降级回规则", label, fileName);
            return null;
        }
        if (!Files.isRegularFile(candidate) || !Files.isReadable(candidate)) {
            log.warn("[llm-routing-semantic] 未找到可读{}: {}，静默降级回启发式规则", label, candidate);
            return null;
        }
        try {
            long size = Files.size(candidate);
            if (size <= 0L || size > maxBytes) {
                log.warn("[llm-routing-semantic] {}大小 {} 字节超出允许范围 (1..{})，拒绝加载并降级回规则",
                        label, size, maxBytes);
                return null;
            }
        } catch (Exception e) {
            log.warn("[llm-routing-semantic] 读取{}元信息失败: {}", label, e.getMessage());
            return null;
        }
        return candidate;
    }

    private static void closeSessionQuietly(OrtSession session) {
        if (session == null) {
            return;
        }
        try {
            session.close();
        } catch (Exception ignored) {
            // 停机或加载回滚静默清理
        }
    }
}
