package com.yonagi.verse.modules.llm.infra.routing;

import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.SemanticAnchor;
import com.yonagi.verse.modules.llm.domain.routing.SemanticAnchorLookup;
import com.yonagi.verse.modules.llm.domain.routing.SemanticEmbeddingPort;
import com.yonagi.verse.modules.llm.domain.routing.TaskDomain;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties.ClassifierMode;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 语义原型锚点目录注册表（{@code @PostConstruct} 加载内置 {@code llm-routing-anchors.yml} 或外部覆写文件，
 * 并通过 {@link SemanticEmbeddingPort#embedForBootstrap} 一次性预编码为不可变归一化向量表）。
 *
 * <p>因构造注入 {@link SemanticEmbeddingPort}，Spring 保证底层 ONNX 引擎先完成初始化与预热，
 * 随后本注册表再执行预编码，完全绕过运行期热路径 LRU 缓存与 35ms 超时限制。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SemanticAnchorRegistry implements SemanticAnchorLookup {

    private static final String BUILTIN_ANCHORS_RESOURCE = "llm-routing-anchors.yml";
    private static final long MAX_ANCHOR_FILE_BYTES = 2L * 1024L * 1024L;
    private static final int MAX_ANCHORS_COUNT = 512;
    private static final long MIN_BOOTSTRAP_TIMEOUT_MS = 500L;
    private static final long MIN_PER_CALL_TIMEOUT_MS = 10L;
    private static final int MAX_CONSECUTIVE_FAILURES = 3;

    private final LlmRoutingProperties properties;
    private final SemanticEmbeddingPort embeddingPort;

    private volatile List<SemanticAnchor> preEncodedAnchors = List.of();
    private volatile boolean ready;

    @PostConstruct
    public void initialize() {
        initialize(System::nanoTime);
    }

    void initialize(LongSupplier nanoClock) {
        LlmRoutingProperties.Classifier cfg = properties.getClassifier();
        if (cfg == null || cfg.getMode() == null || cfg.getMode() == ClassifierMode.HEURISTIC) {
            markUnavailable();
            return;
        }
        if (embeddingPort == null || !embeddingPort.isReady()) {
            markUnavailable();
            return;
        }
        long startNanos = nanoClock.getAsLong();
        LoadedRawAnchors loaded = loadRawAnchors(cfg.getAnchorsPath());
        List<RawAnchor> rawAnchors = loaded.anchors();
        if (rawAnchors.isEmpty()) {
            log.warn("[llm-routing-semantic] 未加载到有效语义锚点条目，语义分类将降级回启发式规则");
            markUnavailable();
            return;
        }

        long bootstrapTimeoutMs = Math.max(MIN_BOOTSTRAP_TIMEOUT_MS, cfg.getBootstrapTimeoutMs());
        long deadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(bootstrapTimeoutMs);
        int targetCount = Math.min(rawAnchors.size(), MAX_ANCHORS_COUNT);
        List<SemanticAnchor> encoded = new ArrayList<>(targetCount);
        EnumSet<ComplexityTier> coveredTiers = EnumSet.noneOf(ComplexityTier.class);
        int expectedDim = -1;
        int failedCount = 0;
        int consecutiveFailures = 0;
        String abortReason = null;

        for (int i = 0; i < targetCount; i++) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoClock.getAsLong());
            if (remainingMs < MIN_PER_CALL_TIMEOUT_MS) {
                abortReason = "bootstrap_timeout_budget_exhausted";
                break;
            }
            RawAnchor raw = rawAnchors.get(i);
            SemanticEmbeddingPort.EmbeddingOutcome outcome;
            try {
                outcome = embeddingPort.embedForBootstrap(raw.text(), remainingMs);
            } catch (RuntimeException e) {
                failedCount++;
                consecutiveFailures++;
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    abortReason = "consecutive_failures(" + e.getClass().getSimpleName() + ")";
                    break;
                }
                continue;
            }
            if (outcome == null) {
                failedCount++;
                consecutiveFailures++;
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    abortReason = "consecutive_null_outcomes";
                    break;
                }
                continue;
            }
            if (outcome.status() == SemanticEmbeddingPort.Status.UNAVAILABLE) {
                failedCount++;
                abortReason = "engine_unavailable";
                break;
            }
            if (outcome.status() != SemanticEmbeddingPort.Status.OK
                    || outcome.vector() == null || outcome.vector().length == 0) {
                failedCount++;
                consecutiveFailures++;
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    abortReason = "consecutive_failures(" + outcome.status() + ")";
                    break;
                }
                continue;
            }
            if (expectedDim < 0) {
                expectedDim = outcome.vector().length;
            } else if (outcome.vector().length != expectedDim) {
                failedCount++;
                consecutiveFailures++;
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    abortReason = "consecutive_dim_mismatch";
                    break;
                }
                continue;
            }
            consecutiveFailures = 0;
            encoded.add(new SemanticAnchor(
                    raw.id(), raw.category(), raw.tier(), raw.domain(), raw.weight(), outcome.vector()));
            coveredTiers.add(raw.tier());
        }

        long elapsedMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nanoClock.getAsLong() - startNanos));
        if (abortReason != null) {
            log.warn("[llm-routing-semantic] 语义锚点预编码提前中止（reason={}, loaded={}/{}, failed={}, elapsedMs={}），降级回启发式规则",
                    abortReason, encoded.size(), targetCount, failedCount, elapsedMs);
            markUnavailable();
            return;
        }
        if (loaded.builtin() && (failedCount > 0 || encoded.size() != targetCount)) {
            log.warn("[llm-routing-semantic] 内置语义锚点未完整预编码（loaded={}/{}, failed={}, elapsedMs={}），执行 fail-closed 降级回启发式规则",
                    encoded.size(), targetCount, failedCount, elapsedMs);
            markUnavailable();
            return;
        }
        if (encoded.isEmpty() || coveredTiers.size() < ComplexityTier.values().length) {
            EnumSet<ComplexityTier> missingTiers = EnumSet.complementOf(coveredTiers);
            log.warn("[llm-routing-semantic] 语义锚点档位覆盖不完整（loaded={}/{}, failed={}, missingTiers={}, elapsedMs={}），执行 fail-closed 降级回启发式规则",
                    encoded.size(), targetCount, failedCount, missingTiers, elapsedMs);
            markUnavailable();
            return;
        }
        this.preEncodedAnchors = List.copyOf(encoded);
        this.ready = true;
        log.info("[llm-routing-semantic] 语义锚点预编码完成: source={}, loaded={}, failed={}, dim={}, elapsedMs={}",
                loaded.builtin() ? "builtin" : "external", encoded.size(), failedCount, expectedDim, elapsedMs);
    }

    private void markUnavailable() {
        this.ready = false;
        this.preEncodedAnchors = List.of();
    }

    @Override
    public boolean isReady() {
        return ready && !preEncodedAnchors.isEmpty();
    }

    @Override
    public List<SemanticAnchor> anchors() {
        return preEncodedAnchors;
    }

    private LoadedRawAnchors loadRawAnchors(String externalPath) {
        if (externalPath != null && !externalPath.isBlank()) {
            Path path = Path.of(externalPath.trim()).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
                log.warn("[llm-routing-semantic] 外部锚点文件不存在或不可读: {}，回退内置锚点目录", path);
            } else {
                try {
                    long size = Files.size(path);
                    if (size <= 0L || size > MAX_ANCHOR_FILE_BYTES) {
                        log.warn("[llm-routing-semantic] 外部锚点文件大小 {} 字节超限，回退内置锚点目录", size);
                    } else {
                        try (InputStream in = Files.newInputStream(path)) {
                            return new LoadedRawAnchors(parseYamlStream(in), false);
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    log.warn("[llm-routing-semantic] 加载外部锚点文件失败，回退内置锚点目录: {}", e.getMessage());
                }
            }
        }
        ClassPathResource builtin = new ClassPathResource(BUILTIN_ANCHORS_RESOURCE);
        if (!builtin.exists()) {
            log.warn("[llm-routing-semantic] 未找到内置锚点目录 {}", BUILTIN_ANCHORS_RESOURCE);
            return new LoadedRawAnchors(List.of(), true);
        }
        try (InputStream in = builtin.getInputStream()) {
            return new LoadedRawAnchors(parseYamlStream(in), true);
        } catch (IOException | RuntimeException e) {
            log.warn("[llm-routing-semantic] 解析内置锚点目录失败: {}", e.getMessage());
            return new LoadedRawAnchors(List.of(), true);
        }
    }

    static List<RawAnchor> parseYamlStream(InputStream in) {
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);
        loaderOptions.setMaxAliasesForCollections(10);
        loaderOptions.setNestingDepthLimit(10);
        Yaml yaml = new Yaml(new SafeConstructor(loaderOptions));
        Object rootObj = yaml.load(in);
        if (!(rootObj instanceof Map<?, ?> root)) {
            return List.of();
        }
        Object rawList = root.get("anchors");
        if (!(rawList instanceof List<?> items)) {
            return List.of();
        }
        List<RawAnchor> parsed = new ArrayList<>(Math.min(items.size(), MAX_ANCHORS_COUNT));
        for (Object item : items) {
            if (parsed.size() >= MAX_ANCHORS_COUNT) {
                break;
            }
            if (!(item instanceof Map<?, ?> row)) {
                continue;
            }
            String id = str(row.get("id"));
            String category = str(row.get("category"));
            String tierRaw = str(row.get("tier"));
            String domainRaw = str(row.get("domain"));
            String text = str(row.get("text"));
            if (id.isEmpty() || text.isEmpty() || tierRaw.isEmpty() || domainRaw.isEmpty()) {
                continue;
            }
            ComplexityTier tier;
            TaskDomain domain;
            try {
                tier = ComplexityTier.valueOf(tierRaw.toUpperCase(Locale.ROOT));
                domain = TaskDomain.valueOf(domainRaw.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            double weight = positiveDouble(row.get("weight"), 1.0D);
            parsed.add(new RawAnchor(id, category.isEmpty() ? tier.name() : category, tier, domain, weight, text));
        }
        return parsed;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static double positiveDouble(Object value, double fallback) {
        if (value instanceof Number num) {
            double d = num.doubleValue();
            return Double.isFinite(d) && d > 0.0D ? d : fallback;
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                double d = Double.parseDouble(s.trim());
                return Double.isFinite(d) && d > 0.0D ? d : fallback;
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private record LoadedRawAnchors(List<RawAnchor> anchors, boolean builtin) {
    }

    record RawAnchor(
            String id,
            String category,
            ComplexityTier tier,
            TaskDomain domain,
            double weight,
            String text) {
    }
}
