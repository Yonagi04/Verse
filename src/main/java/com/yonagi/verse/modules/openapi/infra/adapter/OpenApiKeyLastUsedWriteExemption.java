package com.yonagi.verse.modules.openapi.infra.adapter;

import com.yonagi.verse.common.cache.QueryWriteExemption;
import com.yonagi.verse.modules.openapi.infra.mapper.OpenApiKeyMapper;
import org.springframework.stereotype.Component;

/**
 * OpenAPI Key 最近使用时间/IP 回写豁免声明。
 *
 * <p>{@code t_openapi_key} 仅对不可变映射 {@code key_hash -> open_api_key_id} 建立查询缓存，
 * 列表接口不缓存；豁免该固定遥测 SQL 可防止高频 OpenAPI 调用反复触发全表缓存失效。</p>
 */
@Component
public class OpenApiKeyLastUsedWriteExemption implements QueryWriteExemption {

    private static final String LAST_USED_SQL =
            "UPDATE t_openapi_key SET last_used_at = ?, last_used_ip = ?, update_time = update_time "
                    + "WHERE open_api_key_id = ? AND (last_used_at IS NULL OR last_used_at < ?)";

    @Override
    public Class<?> mapper() {
        return OpenApiKeyMapper.class;
    }

    @Override
    public String methodName() {
        return "updateLastUsedIfLater";
    }

    @Override
    public String expectedNormalizedSql() {
        return LAST_USED_SQL;
    }
}
