package com.yonagi.verse.modules.apikey.service;

import com.yonagi.verse.common.cache.QueryCache;
import com.yonagi.verse.modules.apikey.api.ApiKeyBudgetPort;
import com.yonagi.verse.modules.apikey.infra.mapper.ApiKeyMapper;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyPageRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiKeyServiceListCompositionTest {

    @Test
    void listApiKeysExplicitlyComposesMetadataAndLiveStateThroughQueryCacheCheck() {
        ApiKeyListStateAssembler assembler = mock(ApiKeyListStateAssembler.class);
        QueryCache queryCache = mock(QueryCache.class);
        ApiKeyPageRespDTO metadata = new ApiKeyPageRespDTO(List.of(), 0L, 0L, 1, 10);
        ApiKeyPageRespDTO liveView = new ApiKeyPageRespDTO(List.of(), 0L, 0L, 1, 10);

        when(assembler.listApiKeyMetadata(7L, 20L, 1, 10)).thenReturn(metadata);
        when(assembler.withCurrentListState(7L, 20L, metadata)).thenReturn(liveView);
        when(queryCache.check(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Supplier<ApiKeyPageRespDTO> supplier = invocation.getArgument(0);
            return supplier.get();
        });

        ApiKeyService service = new ApiKeyService(
                mock(ApiKeyMapper.class),
                mock(TenantAccessPort.class),
                mock(ApiKeyBudgetPort.class),
                assembler,
                queryCache,
                mock(StringRedisTemplate.class));

        ApiKeyPageRespDTO actual = service.listApiKeys(7L, 20L, 1, 10);

        assertSame(liveView, actual);
        verify(assembler).listApiKeyMetadata(7L, 20L, 1, 10);
        verify(queryCache).check(any());
        verify(assembler).withCurrentListState(7L, 20L, metadata);
    }
}
