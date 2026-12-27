package com.yonagi.verse.modules.llm.domain.routing;

import java.util.Optional;

/**
 * 平台先验模型知识库查找端口（由 infra 层加载配置文件实现）。
 */
public interface ModelCatalogLookup {

    /**
     * 按供应商标识与上游模型名查找匹配的先验能力画像。
     *
     * @param provider  供应商标识（如 {@code openai}、{@code deepseek}）
     * @param modelName 上游模型名（如 {@code gpt-4o-mini}、{@code deepseek-reasoner}）
     * @return 命中的先验条目
     */
    Optional<ModelCatalogEntry> match(String provider, String modelName);
}
