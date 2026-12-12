package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.provider.AdapterRegistration;
import com.yonagi.verse.modules.llm.infra.provider.AdapterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModelResolverCapabilityTest {

    @Test
    void cachedCustomServiceRetainsLegacyChatAndTenantIsolation() {
        LlmServiceMapper services = mock(LlmServiceMapper.class);
        when(services.countCallableService(anyLong(), anyLong())).thenReturn(1);
        LlmServiceCapabilityMapper capabilities = mock(LlmServiceCapabilityMapper.class);
        AdapterRegistry registry = new AdapterRegistry(List.of(
                registration(ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT)));
        DefaultModelResolver resolver = new DefaultModelResolver(
                new ModelRouteCacheReader(services, capabilities, registry),
                new ModelAvailabilityChecker(services));
        LlmServiceDO service = service(1);
        when(services.selectOne(any())).thenReturn(service, service, null);

        assertEquals("unknown-provider", resolver.resolve(2L, "alias").getProvider());
        resolver.requireBinding(service, ModelOperation.CHAT_COMPLETIONS);
        assertThrows(ClientException.class, () -> resolver.requireBinding(service, ModelOperation.EMBEDDINGS));
        ClientException notFound = assertThrows(ClientException.class, () -> resolver.resolve(3L, "alias"));
        assertEquals(LlmForwardErrorCodeEnum.MODEL_NOT_FOUND.code(), notFound.getErrorCode());
        verify(services, times(3)).selectOne(any());
    }

    @Test
    void disabledCachedServiceDoesNotRoute() {
        LlmServiceMapper mapper = mock(LlmServiceMapper.class);
        LlmServiceDO disabled = service(0);
        when(mapper.selectOne(any())).thenReturn(disabled, disabled);
        DefaultModelResolver resolver = new DefaultModelResolver(
                new ModelRouteCacheReader(mapper, mock(LlmServiceCapabilityMapper.class),
                        new AdapterRegistry(List.of())),
                new ModelAvailabilityChecker(mapper));
        ClientException ex = assertThrows(ClientException.class, () -> resolver.resolve(2L, "alias"));
        assertEquals(LlmForwardErrorCodeEnum.MODEL_NOT_CONFIGURED.code(), ex.getErrorCode());
    }

    @Test
    void explicitEmbeddingsOnlyBindingNeverEnablesImplicitChat() {
        LlmServiceCapabilityMapper capabilities = mock(LlmServiceCapabilityMapper.class);
        LlmServiceCapabilityDO embedding = new LlmServiceCapabilityDO();
        embedding.setServiceId(10L);
        embedding.setOperation(ModelOperation.EMBEDDINGS.name());
        embedding.setUpstreamProtocol(UpstreamProtocol.OPENAI_COMPAT.name());
        embedding.setEnabled(1);
        when(capabilities.selectOne(any())).thenAnswer(invocation -> null);
        when(capabilities.selectList(any())).thenReturn(List.of(embedding));
        LlmServiceMapper services = mock(LlmServiceMapper.class);
        when(services.countCallableService(anyLong(), anyLong())).thenReturn(1);
        DefaultModelResolver resolver = new DefaultModelResolver(
                new ModelRouteCacheReader(services, capabilities,
                        new AdapterRegistry(List.of(registration(ModelOperation.CHAT_COMPLETIONS,
                                UpstreamProtocol.OPENAI_COMPAT)))),
                new ModelAvailabilityChecker(services));
        assertThrows(ClientException.class, () -> resolver.requireBinding(service(1), ModelOperation.CHAT_COMPLETIONS));
    }

    @Test
    void protocolForRoutesByBusinessServiceIdEvenWhenDatabasePkIsNull() {
        ModelRouteCacheReader reader = mock(ModelRouteCacheReader.class);
        ModelAvailabilityChecker availability = mock(ModelAvailabilityChecker.class);
        DefaultModelResolver resolver = new DefaultModelResolver(reader, availability);
        LlmServiceDO service = service(1); // id == null, serviceId == 10L
        when(reader.loadProtocol(10L, "unknown-provider", ModelOperation.CHAT_COMPLETIONS))
                .thenReturn(UpstreamProtocol.OPENAI_COMPAT);

        UpstreamProtocol protocol = resolver.protocolFor(service, ModelOperation.CHAT_COMPLETIONS);

        assertEquals(UpstreamProtocol.OPENAI_COMPAT, protocol);
        verify(availability, times(1)).requireAvailable(service);
        verify(reader, times(1)).loadProtocol(10L, "unknown-provider", ModelOperation.CHAT_COMPLETIONS);
    }

    @Test
    void protocolForRejectsMissingServiceId() {
        DefaultModelResolver resolver = new DefaultModelResolver(
                mock(ModelRouteCacheReader.class), mock(ModelAvailabilityChecker.class));
        LlmServiceDO noServiceId = LlmServiceDO.builder().id(99L).tenantId(2L).name("alias").status(1).build();
        assertThrows(ClientException.class,
                () -> resolver.protocolFor(noServiceId, ModelOperation.CHAT_COMPLETIONS));
    }

    private LlmServiceDO service(int status) {
        LlmServiceDO result = LlmServiceDO.builder().serviceId(10L).tenantId(2L).name("alias")
                .provider("unknown-provider").status(status).build();
        result.setDelFlag(0);
        return result;
    }

    private AdapterRegistration registration(ModelOperation operation, UpstreamProtocol protocol) {
        return new AdapterRegistration() {
            @Override
            public ModelOperation operation() {
                return operation;
            }

            @Override
            public UpstreamProtocol protocol() {
                return protocol;
            }

            @Override
            public String provider() {
                return null;
            }
        };
    }
}
