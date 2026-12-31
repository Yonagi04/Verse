package com.yonagi.verse.modules.llm.domain.routing;

import java.util.List;

/**
 * 预编码语义原型锚点只读查询端口（对齐 {@link ModelCatalogLookup} 领域端口模式）。
 */
public interface SemanticAnchorLookup {

    /**
     * 锚点库是否已完成加载与预编码。
     */
    boolean isReady();

    /**
     * 返回不可变预编码锚点列表（未就绪时返回空列表，永不返回 {@code null}）。
     */
    List<SemanticAnchor> anchors();
}
