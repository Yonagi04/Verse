package com.yonagi.verse.modules.llm.infra.routing;

import com.yonagi.verse.modules.llm.domain.routing.ModelCatalogEntry;
import com.yonagi.verse.modules.llm.domain.routing.ModelCatalogLookup;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 平台内置主流模型能力先验目录注册表（启动时从 {@code llm-routing-catalog.yml} 加载并预编译正则）。
 */
@Slf4j
@Component
public class ModelCatalogRegistry implements ModelCatalogLookup {

    private static final String CATALOG_RESOURCE = "llm-routing-catalog.yml";

    private final List<ModelCatalogEntry> entries;

    public ModelCatalogRegistry() {
        this.entries = loadEntries();
    }

    /** 供单测直接构造自定义先验条目列表。 */
    public ModelCatalogRegistry(List<ModelCatalogEntry> entries) {
        this.entries = entries == null ? List.of() : List.copyOf(entries);
    }

    @Override
    public Optional<ModelCatalogEntry> match(String provider, String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return Optional.empty();
        }
        String normalizedProvider = provider == null ? "" : provider.trim();
        String normalizedModel = modelName.trim();
        for (ModelCatalogEntry entry : entries) {
            if (entry.providerPattern().matcher(normalizedProvider).matches()
                    && entry.modelPattern().matcher(normalizedModel).matches()) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    @SuppressWarnings("unchecked")
    private List<ModelCatalogEntry> loadEntries() {
        ClassPathResource resource = new ClassPathResource(CATALOG_RESOURCE);
        if (!resource.exists()) {
            log.warn("[llm-routing] 未找到内置先验模型目录 {}, 将完全依赖启发式推断与租户覆写", CATALOG_RESOURCE);
            return List.of();
        }
        LoaderOptions loaderOptions = new LoaderOptions();
        Yaml yaml = new Yaml(new SafeConstructor(loaderOptions));
        try (InputStream input = resource.getInputStream()) {
            Object rootObj = yaml.load(input);
            if (!(rootObj instanceof Map<?, ?> root)) {
                return List.of();
            }
            Object rawEntries = root.get("entries");
            if (!(rawEntries instanceof List<?> list)) {
                return List.of();
            }
            List<ModelCatalogEntry> parsed = new ArrayList<>(list.size());
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> row)) {
                    continue;
                }
                String providerRegex = stringVal(row.get("provider"), ".*");
                String modelRegex = stringVal(row.get("pattern"), null);
                if (modelRegex == null || modelRegex.isBlank()) {
                    continue;
                }
                parsed.add(new ModelCatalogEntry(
                        Pattern.compile("^(" + providerRegex + ")$", Pattern.CASE_INSENSITIVE),
                        Pattern.compile(modelRegex, Pattern.CASE_INSENSITIVE),
                        clamp(intVal(row.get("tier"), 2), 1, 4),
                        clamp(intVal(row.get("generalScore"), 75), 0, 100),
                        clamp(intVal(row.get("reasoningScore"), 75), 0, 100),
                        clamp(intVal(row.get("codingScore"), 75), 0, 100),
                        clamp(intVal(row.get("speedScore"), 75), 0, 100)
                ));
            }
            log.info("[llm-routing] 已加载平台先验模型目录 {} 条规则", parsed.size());
            return List.copyOf(parsed);
        } catch (IOException | RuntimeException e) {
            log.warn("[llm-routing] 加载平台先验模型目录失败，降级为空目录", e);
            return List.of();
        }
    }

    private static String stringVal(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value).trim();
    }

    private static int intVal(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String str) {
            try {
                return Integer.parseInt(str.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
