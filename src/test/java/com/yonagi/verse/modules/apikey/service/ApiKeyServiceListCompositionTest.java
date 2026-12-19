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

    @Test
    void createAndUpdateApiKeyEnforcePlanKeyCapAndRateLimitDelta() {
        var dbConfig = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(dbConfig, "apikey-plan-test"),
                com.yonagi.verse.modules.apikey.infra.entity.ApiKeyDO.class);

        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
        ApiKeyBudgetPort budgetPort = mock(ApiKeyBudgetPort.class);
        ApiKeyService service = new ApiKeyService(
                mapper, tenantAccess, budgetPort,
                mock(ApiKeyListStateAssembler.class), mock(QueryCache.class), mock(StringRedisTemplate.class));

        TenantAccessPort.TenantSnapshot freeSnap = new TenantAccessPort.TenantSnapshot(
                20L, "Team", "TEAM", com.yonagi.verse.modules.tenant.api.TenantPlanTier.FREE,
                0L, 1L, 1, null, null, 0, 0, 0);
        when(tenantAccess.lockActiveTenantForUpdate(20L)).thenReturn(freeSnap);
        when(mapper.lockActiveKeyOwner(7L)).thenReturn(7L);

        // 1. 活跃 Key 达免费版上限（5）拒绝创建
        when(mapper.countActiveKeysByTenant(org.mockito.ArgumentMatchers.eq(20L), any())).thenReturn(5L);
        var createReq = new com.yonagi.verse.modules.apikey.web.dto.ApiKeyCreateReqDTO();
        createReq.setName("k1");
        var capEx = org.junit.jupiter.api.Assertions.assertThrows(
                com.yonagi.verse.common.convention.exception.ClientException.class,
                () -> service.createApiKey(7L, 20L, createReq));
        org.junit.jupiter.api.Assertions.assertEquals(
                com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_API_KEY_LIMIT_EXCEEDED.code(),
                capEx.getErrorCode());

        // 2. RPM / TPM 超出免费版硬顶拒绝创建
        when(mapper.countActiveKeysByTenant(org.mockito.ArgumentMatchers.eq(20L), any())).thenReturn(1L);
        createReq.setRpm(100);
        var rpmEx = org.junit.jupiter.api.Assertions.assertThrows(
                com.yonagi.verse.common.convention.exception.ClientException.class,
                () -> service.createApiKey(7L, 20L, createReq));
        org.junit.jupiter.api.Assertions.assertEquals(
                com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP.code(),
                rpmEx.getErrorCode());

        createReq.setRpm(60);
        createReq.setTpm(200_000);
        var tpmEx = org.junit.jupiter.api.Assertions.assertThrows(
                com.yonagi.verse.common.convention.exception.ClientException.class,
                () -> service.createApiKey(7L, 20L, createReq));
        org.junit.jupiter.api.Assertions.assertEquals(
                com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP.code(),
                tpmEx.getErrorCode());

        // 3. updateApiKey：过期 Key 重新激活触顶被拦截；未超限时保留降级前旧 RPM 放行
        com.yonagi.verse.modules.apikey.api.ApiKeyBudgetState expiredKey =
                new com.yonagi.verse.modules.apikey.api.ApiKeyBudgetState();
        expiredKey.setApiKeyId(99L);
        expiredKey.setUserId(7L);
        expiredKey.setTenantId(20L);
        expiredKey.setStatus(2);
        expiredKey.setRateLimitRpm(200);
        expiredKey.setRateLimitTpm(500_000);
        expiredKey.setCostConfigVersion(0L);
        when(budgetPort.lockOwnedKey(20L, 99L, 7L)).thenReturn(expiredKey);
        when(mapper.countActiveKeysByTenant(org.mockito.ArgumentMatchers.eq(20L), any())).thenReturn(5L);

        var updateReq = new com.yonagi.verse.modules.apikey.web.dto.ApiKeyUpdateReqDTO();
        updateReq.setName("k-reactivate");
        updateReq.setRpm(200);
        updateReq.setTpm(500_000);
        var reactivateEx = org.junit.jupiter.api.Assertions.assertThrows(
                com.yonagi.verse.common.convention.exception.ClientException.class,
                () -> service.updateApiKey(7L, 20L, 99L, updateReq));
        org.junit.jupiter.api.Assertions.assertEquals(
                com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_API_KEY_LIMIT_EXCEEDED.code(),
                reactivateEx.getErrorCode());

        when(mapper.countActiveKeysByTenant(org.mockito.ArgumentMatchers.eq(20L), any())).thenReturn(2L);
        when(mapper.update(any())).thenReturn(1);
        org.junit.jupiter.api.Assertions.assertEquals(Boolean.TRUE, service.updateApiKey(7L, 20L, 99L, updateReq));
    }
}
