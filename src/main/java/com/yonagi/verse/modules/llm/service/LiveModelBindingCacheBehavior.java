package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.cache.QueryCacheBehavior;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 协议缓存命中也须复核资源，覆盖备用模型和 Playground 的绑定读取。 */
@Component
@RequiredArgsConstructor
public class LiveModelBindingCacheBehavior implements QueryCacheBehavior {

    private final ModelAvailabilityChecker availabilityChecker;

    @Override
    public Object currentView(Object target, Object[] args, Object cached) {
        availabilityChecker.requireAvailable((LlmServiceDO) args[0]);
        return cached;
    }
}
