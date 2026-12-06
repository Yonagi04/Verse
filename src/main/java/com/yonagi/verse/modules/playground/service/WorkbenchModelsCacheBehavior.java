package com.yonagi.verse.modules.playground.service;

import com.yonagi.verse.common.cache.QueryCache;
import com.yonagi.verse.common.cache.QueryCacheBehavior;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.ModelVO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/** 模型元数据缓存后实时计算价格。 */
@Component
@RequiredArgsConstructor
public class WorkbenchModelsCacheBehavior implements QueryCacheBehavior {

    private final WorkbenchModelPricingAssembler modelPricingAssembler;

    @Override
    public Object load(Object target, Object[] args, QueryCache.Loader original) {
        return modelPricingAssembler.modelMetadata((UserContext) args[0], (Long) args[1]);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Object currentView(Object target, Object[] args, Object cached) {
        return modelPricingAssembler.withCurrentPrices((Long) args[1], (List<ModelVO>) cached);
    }
}
