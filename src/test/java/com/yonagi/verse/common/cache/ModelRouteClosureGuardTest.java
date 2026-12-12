package com.yonagi.verse.common.cache;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.provider.AdapterRegistry;
import com.yonagi.verse.modules.llm.service.ModelAvailabilityChecker;
import com.yonagi.verse.modules.llm.service.ModelRouteCacheReader;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.service.DefaultModelResolver;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelRouteClosureGuardTest {
    @Test
    void cachedRouteAndProtocolCannotAuthorizeClosedProviders() throws Throwable {
        QueryCache cache = mock(QueryCache.class);
        LlmServiceMapper models = mock(LlmServiceMapper.class);
        LlmServiceDO snapshot = LlmServiceDO.builder().tenantId(20L).serviceId(30L).createdBy(1L)
                .name("alias").status(1).build();
        snapshot.setDelFlag(0);
        when(models.countCallableService(20L, 30L)).thenReturn(1);
        // 始终返回旧缓存，模拟缓存失效失败；授权必须由实时 SQL 决定。
        when(cache.get(anyString(), anyString(), any(), any(), any(), anyLong(), any(), any(), any(), any()))
                .thenAnswer(call -> call.<String>getArgument(0).endsWith("resolve") ? snapshot : UpstreamProtocol.OPENAI_COMPAT);
        var availability = new ModelAvailabilityChecker(models);
        var readerTarget = new ModelRouteCacheReader(models, mock(LlmServiceCapabilityMapper.class),
                new AdapterRegistry(List.of()));
        var factory = new AspectJProxyFactory(readerTarget);
        factory.setProxyTargetClass(true);
        factory.addAspect(QueryCacheTestSupport.aspect(cache));
        ModelRouteCacheReader cachedReader = factory.getProxy();
        ModelResolver resolver = new DefaultModelResolver(cachedReader, availability);
        assertEquals(snapshot, resolver.resolve(20L, "alias"));
        assertEquals(UpstreamProtocol.OPENAI_COMPAT, resolver.protocolFor(snapshot, ModelOperation.CHAT_COMPLETIONS));

        when(models.countCallableService(20L, 30L)).thenReturn(0);

        assertThrows(ClientException.class, () -> resolver.resolve(20L, "alias"));
        assertThrows(ClientException.class, () -> resolver.protocolFor(snapshot, ModelOperation.CHAT_COMPLETIONS));
        verify(models, never()).selectOne(any());
    }
}
