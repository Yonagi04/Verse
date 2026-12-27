package com.yonagi.verse.modules.llm.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.cache.NoQueryAccess;
import com.yonagi.verse.common.cache.QueryCacheTtl;
import com.yonagi.verse.common.cache.QueryCached;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * OpenAI 兼容模型列表启用服务别名缓存读取器（独立 Bean 承接 {@code @QueryCached}，避免同类自调用绕过 AOP）。
 */
@Component
@RequiredArgsConstructor
public class OpenAiModelListCacheReader {

    private final LlmServiceMapper llmServiceMapper;

    /**
     * 读取租户内已启用的普通模型服务别名列表（仅依赖 {@code t_llm_service}）。
     *
     * @param tenantId 租户业务 ID
     * @return 去重后的启用服务别名列表
     */
    @QueryCached(name = "LlmForwardServiceImpl.listModels",
            keyPrefix = RedisKeyConstant.LLM_SERVICE_OPENAI_MODELS_KEY,
            seconds = QueryCacheTtl.HOURS_4,
            access = NoQueryAccess.class,
            tables = {"t_llm_service"})
    public List<String> listEnabledServiceNames(Long tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        return llmServiceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                        .eq(LlmServiceDO::getTenantId, tenantId)
                        .eq(LlmServiceDO::getStatus, 1)
                        .eq(LlmServiceDO::getDelFlag, 0))
                .stream()
                .map(LlmServiceDO::getName)
                .distinct()
                .toList();
    }
}
