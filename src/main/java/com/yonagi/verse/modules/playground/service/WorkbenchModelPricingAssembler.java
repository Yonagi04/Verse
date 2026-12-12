package com.yonagi.verse.modules.playground.service;

import com.yonagi.verse.common.cache.QueryCacheTtl;
import com.yonagi.verse.common.cache.QueryCached;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.LlmModelReadPort;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.PricingResolverPort;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.playground.domain.PlaygroundErrorCodeEnum;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.CapabilitiesVO;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.ModelVO;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.PricingVO;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * Workbench 模型元数据读取与实时定价拼装器，消除缓存行为与工作台服务实现之间的环依赖。
 */
@Component
@RequiredArgsConstructor
public class WorkbenchModelPricingAssembler {

    private final PlaygroundService playgroundService;
    private final LlmModelReadPort llmModels;
    private final PricingResolverPort pricingResolver;

    /** 缓存只保存模型元数据，不冻结随请求时间变化的最终价格。 */
    @QueryCached(name = "PlaygroundWorkbenchServiceImpl.models",
            keyPrefix = RedisKeyConstant.PLAYGROUND_WORKBENCH_MODELS_KEY,
            seconds = QueryCacheTtl.HOURS_4,
            access = PlaygroundQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant", "t_llm_service", "t_llm_service_capability"})
    public List<ModelVO> modelMetadata(UserContext actor, Long tenant) {
        return playgroundService.models(actor, tenant).items().stream().map(item -> {
            Long serviceId = Long.valueOf(item.serviceId());
            LlmModelReadPort.LlmModelView service = llmModels.findActiveService(tenant, serviceId)
                    .orElseThrow(() -> new ClientException(PlaygroundErrorCodeEnum.MODEL_UNAVAILABLE));
            UpstreamProtocol protocol = llmModels.resolveProtocol(tenant, serviceId, ModelOperation.CHAT_COMPLETIONS)
                    .orElseThrow(() -> new ClientException(PlaygroundErrorCodeEnum.MODEL_UNAVAILABLE));
            CapabilitiesVO capabilities = PlaygroundConfiguration.capabilities(service, protocol);
            return new ModelVO(item.serviceId(), item.name(), item.provider(), item.description(),
                    item.contextWindow(), capabilities, null);
        }).toList();
    }

    /** 命中元数据后按当前请求时间计算价格，不修改缓存中的模型视图。 */
    public List<ModelVO> withCurrentPrices(Long tenant, List<ModelVO> metadata) {
        Instant startedAt = Instant.now();
        return metadata.stream().map(item -> {
            PricingSnapshot price = pricingResolver.resolve(tenant, Long.valueOf(item.getServiceId()), startedAt);
            PricingVO pricing = price.priced() ? new PricingVO(price.currency(), price.billingMode(),
                    price.cacheMissInputPriceFen(), price.outputPriceFen(), price.requestPriceFen(),
                    price.periodType()) : null;
            return new ModelVO(item.getServiceId(), item.getName(), item.getProvider(), item.getDescription(),
                    item.getContextWindow(), item.getCapabilities(), pricing);
        }).toList();
    }
}
