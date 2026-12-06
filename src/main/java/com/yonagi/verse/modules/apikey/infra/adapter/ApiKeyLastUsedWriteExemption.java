package com.yonagi.verse.modules.apikey.infra.adapter;

import com.yonagi.verse.common.cache.QueryWriteExemption;
import com.yonagi.verse.modules.apikey.infra.mapper.ApiKeyMapper;
import org.springframework.stereotype.Component;

/** API Key 最近使用时间由列表查询每次批量回源补充，不进入结果缓存，仅豁免此固定 SQL。 */
@Component
public class ApiKeyLastUsedWriteExemption implements QueryWriteExemption {

    private static final String LAST_USED_SQL = "UPDATE t_api_key SET last_used_at = ? WHERE api_key_id = ? "
            + "AND (last_used_at IS NULL OR last_used_at < ?)";

    @Override
    public Class<?> mapper() {
        return ApiKeyMapper.class;
    }

    @Override
    public String methodName() {
        return "updateLastUsedAtIfLater";
    }

    @Override
    public String expectedNormalizedSql() {
        return LAST_USED_SQL;
    }
}
