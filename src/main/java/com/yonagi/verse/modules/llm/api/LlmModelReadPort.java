package com.yonagi.verse.modules.llm.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 模型服务与能力只读目录端口，供预算补账查询与演练场读取模型元数据，禁止跨模块直连 {@code LlmServiceMapper}。
 */
public interface LlmModelReadPort {

    /** 查询指定租户下未删除的单个模型服务视图（不限制启用状态）。 */
    Optional<LlmModelView> findService(Long tenantId, Long serviceId);

    /** 查询指定租户下启用中的单个模型服务视图。 */
    Optional<LlmModelView> findActiveService(Long tenantId, Long serviceId);

    /** 列出指定租户下全部启用中的模型服务，按服务 ID 升序排列。 */
    List<LlmModelView> listActiveServices(Long tenantId);

    /** 列出指定租户下全部启用中的模型服务，按服务展示名称升序排列。 */
    List<LlmModelView> listActiveServicesByName(Long tenantId);

    /** 批量按服务 ID 查询租户内服务别名（不限制启用状态）。 */
    Map<Long, String> findServiceNames(Long tenantId, Collection<Long> serviceIds);

    /** 批量按服务 ID 查询租户内底层模型名称 {@code modelName}（不限制启用状态，供补账历史案例展示）。 */
    Map<Long, String> findModelNames(Long tenantId, Collection<Long> serviceIds);

    /** 在写事务中锁定指定模型服务行，返回是否存在。 */
    boolean lockActiveService(Long tenantId, Long serviceId);

    /** 统计租户下指定服务 ID 中未删除的服务数量。 */
    long countActiveServices(Long tenantId, Collection<Long> serviceIds);

    /** 校验指定启用模型是否支持目标操作并解析其上游协议（不可用或无匹配适配器时返回空）。 */
    Optional<UpstreamProtocol> resolveProtocol(Long tenantId, Long serviceId, ModelOperation operation);

    /** 查询指定模型服务在某能力操作上的配置。 */
    Optional<LlmCapabilityView> findCapability(Long serviceId, String operation);

    /** 在候选服务 ID 中筛选出显式禁用 {@code CHAT_COMPLETIONS} 能力的服务 ID 集合。 */
    Set<Long> findDisabledChatServiceIds(Collection<Long> serviceIds);

    /** 模型服务只读视图（不含加密 API Key）。 */
    record LlmModelView(
            /** 模型服务业务 ID。 */ Long serviceId,
            /** 服务展示名称。 */ String name,
            /** 模型标识名称。 */ String modelName,
            /** 模型厂商标识。 */ String provider,
            /** 服务描述。 */ String description,
            /** 上下文窗口大小。 */ Long contextWindow,
            /** 厂商扩展配置 JSON。 */ String providerSettings,
            /** 状态（1=启用）。 */ Integer status) {
    }

    /** 模型能力绑定只读视图。 */
    record LlmCapabilityView(
            /** 模型服务 ID。 */ Long serviceId,
            /** 操作类型。 */ String operation,
            /** 是否启用。 */ Boolean enabled,
            /** 上游协议。 */ String upstreamProtocol) {
    }
}
