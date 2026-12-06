package com.yonagi.verse.modules.apikey.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * API Key 只读元数据查询端口，供用量报表等下游域查询归属与展示标签，禁止直连 {@code ApiKeyMapper}。
 */
public interface ApiKeyLookupPort {

    /** 查询指定租户下单个 API Key 摘要。 */
    Optional<ApiKeySummary> findKey(Long tenantId, Long apiKeyId);

    /** 按租户（可选按创建人过滤）列出 API Key 摘要列表，按名称升序。 */
    List<ApiKeySummary> listTenantKeys(Long tenantId, Long ownerUserId);

    /** 批量按 ID 查询租户下 API Key 展示标签（名称 + 前缀）。 */
    Map<Long, String> findKeyLabels(Long tenantId, Collection<Long> apiKeyIds);

    /** API Key 摘要视图。 */
    record ApiKeySummary(
            /** API Key 业务 ID。 */ Long apiKeyId,
            /** 创建者用户 ID。 */ Long userId,
            /** API Key 名称。 */ String name,
            /** 脱敏前缀。 */ String keyPrefix) {
    }
}
