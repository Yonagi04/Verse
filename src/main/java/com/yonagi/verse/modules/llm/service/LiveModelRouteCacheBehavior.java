package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.cache.QueryCacheBehavior;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 缓存只提供路由配置，资源和提供者的可用性在每次读取时复核。 */
@Component
@RequiredArgsConstructor
public class LiveModelRouteCacheBehavior implements QueryCacheBehavior {

    private final ModelAvailabilityChecker availabilityChecker;

    @Override
    public boolean cacheFailure(ClientException error) {
        return LlmForwardErrorCodeEnum.MODEL_NOT_FOUND.code().equals(error.getErrorCode());
    }

    @Override
    public Object currentView(Object target, Object[] args, Object cached) {
        availabilityChecker.requireAvailable((LlmServiceDO) cached);
        return cached;
    }
}
