package com.yonagi.verse.modules.llm.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.cache.NoQueryAccess;
import com.yonagi.verse.common.cache.QueryCacheTtl;
import com.yonagi.verse.common.cache.QueryCached;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.provider.AdapterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 模型路由与协议绑定缓存读取器。
 *
 * <p>仅缓存静态路由与能力绑定配置；调用方 {@link DefaultModelResolver} 在命中或回源后
 * 显式执行实时可用性校验，避免通过反射回调和参数下标强转拼装实时状态。</p>
 */
@Component
@RequiredArgsConstructor
public class ModelRouteCacheReader {

    private final LlmServiceMapper llmServiceMapper;
    private final LlmServiceCapabilityMapper capabilityMapper;
    private final AdapterRegistry adapterRegistry;

    /**
     * 按租户和模型别名加载启用中的模型路由配置；模型不存在时返回 {@code null} 以复用
     * {@code QueryCache} 内置负缓存，禁用或跨租户配置异常时直接抛错且不负缓存。
     */
    @QueryCached(name = "ModelResolverImpl.resolve",
            keyPrefix = RedisKeyConstant.LLM_SERVICE_INFO_KEY,
            seconds = QueryCacheTtl.HOURS_4,
            access = NoQueryAccess.class,
            tables = {"t_llm_service", "t_user", "t_tenant"})
    public LlmServiceDO loadRoute(Long tenantId, String model) {
        Long serviceId = resolveServiceId(tenantId, model);
        if (serviceId == null) {
            return null;
        }
        LlmServiceDO service = loadService(serviceId, tenantId);
        if (service == null || !model.equals(service.getName())
                || !Integer.valueOf(1).equals(service.getStatus())) {
            throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_CONFIGURED);
        }
        return service;
    }

    /**
     * 按模型雪花业务 ID、供应商和操作类型解析上游协议；仅使用标量键，避免将含密文 apiKey 的实体纳入缓存键。
     */
    @QueryCached(name = "ModelResolverImpl.protocolFor",
            keyPrefix = RedisKeyConstant.LLM_SERVICE_PROTOCOL_KEY,
            seconds = QueryCacheTtl.HOURS_4,
            access = NoQueryAccess.class,
            tables = {"t_llm_service", "t_llm_service_capability", "t_user", "t_tenant"})
    public UpstreamProtocol loadProtocol(Long serviceId, String provider, ModelOperation operation) {
        LlmServiceCapabilityDO binding = capabilityMapper.selectOne(Wrappers.lambdaQuery(LlmServiceCapabilityDO.class)
                .eq(LlmServiceCapabilityDO::getServiceId, serviceId)
                .eq(LlmServiceCapabilityDO::getOperation, operation.name()));
        // 未完成回填的旧行仅保留原有 Chat 行为。
        if (binding == null && operation == ModelOperation.CHAT_COMPLETIONS) {
            List<LlmServiceCapabilityDO> configured = capabilityMapper.selectList(
                    Wrappers.lambdaQuery(LlmServiceCapabilityDO.class)
                            .eq(LlmServiceCapabilityDO::getServiceId, serviceId));
            if (configured != null && !configured.isEmpty()) {
                throw new ClientException(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
            }
            adapterRegistry.select(provider, operation, UpstreamProtocol.OPENAI_COMPAT);
            return UpstreamProtocol.OPENAI_COMPAT;
        }
        if (binding == null || !Integer.valueOf(1).equals(binding.getEnabled())) {
            throw new ClientException(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }
        try {
            UpstreamProtocol protocol = UpstreamProtocol.valueOf(binding.getUpstreamProtocol());
            adapterRegistry.select(provider, operation, protocol);
            return protocol;
        } catch (IllegalArgumentException e) {
            throw new ClientException(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }
    }

    private Long resolveServiceId(Long tenantId, String model) {
        LlmServiceDO service = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getName, model)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (service == null) {
            return null;
        }
        return service.getServiceId();
    }

    private LlmServiceDO loadService(Long serviceId, Long tenantId) {
        return llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0));
    }
}
