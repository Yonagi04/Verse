package com.yonagi.verse.modules.apikey.service;

import com.yonagi.verse.common.cache.QueryCache;
import com.yonagi.verse.common.cache.QueryCacheBehavior;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyPageRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 缓存 Key 元数据，实时补充使用与到期状态。 */
@Component
@RequiredArgsConstructor
public class ApiKeyListCacheBehavior implements QueryCacheBehavior {

    private final QueryCache cache;
    private final ApiKeyListStateAssembler stateAssembler;

    @Override
    public Object load(Object target, Object[] args, QueryCache.Loader original) {
        return stateAssembler.listApiKeyMetadata(
                (Long) args[0], (Long) args[1], (Integer) args[2], (Integer) args[3]);
    }

    @Override
    public Object currentView(Object target, Object[] args, Object cached) {
        // 高频使用时间只按当前页批量回源，不让每次模型调用清空稳定列表。
        return cache.check(() -> stateAssembler.withCurrentListState(
                (Long) args[0], (Long) args[1], (ApiKeyPageRespDTO) cached));
    }
}
