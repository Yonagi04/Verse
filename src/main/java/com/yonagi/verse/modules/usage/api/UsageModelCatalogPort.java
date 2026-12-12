package com.yonagi.verse.modules.usage.api;

import java.util.List;

/**
 * 用量报表校验与筛选下拉所需的租户模型目录端口，由模型域实现。
 */
public interface UsageModelCatalogPort {

    /** 校验指定模型服务在租户下是否存在（未删除）。 */
    boolean existsActiveService(Long tenantId, Long serviceId);

    /** 列出租户下未删除模型服务的筛选选项（按名称升序）。 */
    List<ModelOption> listActiveServices(Long tenantId);

    /** 报表筛选下拉项。 */
    record ModelOption(
            /** 模型服务 ID。 */ Long serviceId,
            /** 模型别名。 */ String name) {
    }
}
