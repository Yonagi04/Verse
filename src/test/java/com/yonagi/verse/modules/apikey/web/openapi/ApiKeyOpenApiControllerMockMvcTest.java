package com.yonagi.verse.modules.apikey.web.openapi;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.OpenApiExceptionHandler;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import com.yonagi.verse.common.web.OpenApiRequestIds;
import com.yonagi.verse.common.web.OpenApiResponseAdvice;
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.api.ApiKeyErrorCodeEnum;
import com.yonagi.verse.modules.apikey.api.CostBudgetErrorCodeEnum;
import com.yonagi.verse.modules.apikey.api.CostLimitConfig;
import com.yonagi.verse.modules.apikey.service.ApiKeyService;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyCreateReqDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyListRespDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyPageRespDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyRespDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyUpdateReqDTO;
import com.yonagi.verse.modules.apikey.web.openapi.dto.OpenApiApiKeyCreatedRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.web.openapi.TenantOpenApiErrorStatusContributor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证 LLM API Key 开放平台 5 个端点契约、一次性明文禁缓存头、秒级截断、过期 Key 回传与错误码映射。
 */
class ApiKeyOpenApiControllerMockMvcTest {

    private ApiKeyService apiKeyService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        apiKeyService = mock(ApiKeyService.class);
        OpenApiHttpStatusMapper statusMapper = new OpenApiHttpStatusMapper(List.of(
                new TenantOpenApiErrorStatusContributor(),
                new ApiKeyOpenApiErrorStatusContributor()));
        mvc = MockMvcBuilders.standaloneSetup(new ApiKeyOpenApiController(apiKeyService))
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver())
                .setControllerAdvice(new OpenApiExceptionHandler(statusMapper), new OpenApiResponseAdvice())
                .build();
        UserContextHolder.set(new UserContext().setUserId(100L).setUsername("alice"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void listApiKeysReturnsActiveAndExpiredItemsWithStringIdsAndShanghaiTimestamps() throws Exception {
        ApiKeyListRespDTO active = new ApiKeyListRespDTO();
        active.setApiKeyId(9001L);
        active.setName("ci-bot");
        active.setKeyPrefix("sk_1234567");
        active.setStatus(1);
        active.setLastUsedAt(Date.from(Instant.parse("2026-12-24T01:00:00Z")));
        active.setExpiresAt(Date.from(Instant.parse("2027-01-01T00:00:00Z")));
        active.setRateLimitRpm(60);
        active.setRateLimitTpm(10000);
        active.setCreateTime(Date.from(Instant.parse("2026-12-01T02:30:00Z")));
        active.setCostLimit(new CostLimitConfig(false, null, null, null, "0"));

        ApiKeyListRespDTO expired = new ApiKeyListRespDTO();
        expired.setApiKeyId(9002L);
        expired.setName("legacy-bot");
        expired.setKeyPrefix("sk_abcdef0");
        expired.setStatus(2);
        expired.setExpiresAt(Date.from(Instant.parse("2026-12-10T00:00:00Z")));
        expired.setCreateTime(Date.from(Instant.parse("2026-11-01T00:00:00Z")));

        ApiKeyListRespDTO revoked = new ApiKeyListRespDTO();
        revoked.setApiKeyId(9003L);
        revoked.setName("revoked-bot");
        revoked.setKeyPrefix("sk_revoked");
        revoked.setStatus(0);
        revoked.setCreateTime(Date.from(Instant.parse("2026-11-02T00:00:00Z")));

        when(apiKeyService.listApiKeys(100L, 2001L, 1, 20))
                .thenReturn(new ApiKeyPageRespDTO(List.of(active, expired, revoked), 3L, 1L, 1, 20));

        mvc.perform(get("/openapi/v1/tenants/2001/api-keys"))
                .andExpect(status().isOk())
                .andExpect(header().exists(OpenApiRequestIds.HEADER_NAME))
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.requestId").isNotEmpty())
                .andExpect(jsonPath("$.data.total").value(3))
                .andExpect(jsonPath("$.data.items[0].apiKeyId").value("9001"))
                .andExpect(jsonPath("$.data.items[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.items[0].lastUsedAt").value("2026-12-24T09:00:00+08:00"))
                .andExpect(jsonPath("$.data.items[0].expiresAt").value("2027-01-01T08:00:00+08:00"))
                .andExpect(jsonPath("$.data.items[0].createdAt").value("2026-12-01T10:30:00+08:00"))
                .andExpect(jsonPath("$.data.items[1].apiKeyId").value("9002"))
                .andExpect(jsonPath("$.data.items[1].status").value("EXPIRED"))
                .andExpect(jsonPath("$.data.items[2].status").value("REVOKED"));

        // 超出最大分页上限拒绝
        mvc.perform(get("/openapi/v1/tenants/2001/api-keys").param("size", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("A000001"));
    }

    @Test
    void createApiKeyReturns201NoStoreHeadersTruncatesSubSecondsAndMasksToString() throws Exception {
        ApiKeyRespDTO created = new ApiKeyRespDTO();
        created.setApiKeyId(9010L);
        created.setName("prod-key");
        created.setApiKey("sk_secret_plain_value_123456");
        created.setExpiresAt(Date.from(Instant.parse("2027-06-01T04:00:00Z")));
        created.setCostLimit(new CostLimitConfig(false, null, null, null, "0"));
        created.setCreateKeyMessage("仅展示一次");
        when(apiKeyService.createApiKey(eq(100L), eq(2001L), any())).thenReturn(created);

        mvc.perform(post("/openapi/v1/tenants/2001/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"prod-key\",\"expiresAt\":\"2027-06-01T12:00:00.987+08:00\",\"rpm\":120,\"tpm\":50000}"))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.apiKeyId").value("9010"))
                .andExpect(jsonPath("$.data.apiKey").value("sk_secret_plain_value_123456"))
                .andExpect(jsonPath("$.data.expiresAt").value("2027-06-01T12:00:00+08:00"))
                .andExpect(jsonPath("$.data.securityNotice").value("仅展示一次"));

        ArgumentCaptor<ApiKeyCreateReqDTO> captor = ArgumentCaptor.forClass(ApiKeyCreateReqDTO.class);
        verify(apiKeyService).createApiKey(eq(100L), eq(2001L), captor.capture());
        // 毫秒被截断为整秒，避免 MySQL DATETIME 精度差异
        assertEquals(Instant.parse("2027-06-01T04:00:00Z"), captor.getValue().getExpiresAt().toInstant());

        OpenApiApiKeyCreatedRespDTO dto = new OpenApiApiKeyCreatedRespDTO();
        dto.setApiKeyId("9010");
        dto.setApiKey("sk_secret_plain_value_123456");
        assertFalse(dto.toString().contains("sk_secret_plain_value_123456"));

        // Blank createKeyMessage falls back to default security notice
        ApiKeyRespDTO noNotice = new ApiKeyRespDTO();
        noNotice.setApiKeyId(9011L);
        noNotice.setName("default-notice-key");
        noNotice.setApiKey("sk_default_notice_value");
        noNotice.setCreateKeyMessage("   ");
        when(apiKeyService.createApiKey(eq(100L), eq(2001L), any())).thenReturn(noNotice);
        mvc.perform(post("/openapi/v1/tenants/2001/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"default-notice-key\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.securityNotice").isNotEmpty());

        // 过去时间不加 @Future，交由 Service 返回精确领域码 A000600
        when(apiKeyService.createApiKey(eq(100L), eq(2001L), any()))
                .thenThrow(new ClientException(ApiKeyErrorCodeEnum.API_KEY_EXPIRE_DATE_IS_INVALID));
        mvc.perform(post("/openapi/v1/tenants/2001/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"past-key\",\"expiresAt\":\"2020-01-01T00:00:00+08:00\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ApiKeyErrorCodeEnum.API_KEY_EXPIRE_DATE_IS_INVALID.code()));
    }

    @Test
    void updateRevokeAndCostStatusEndpointsEnforceContractsAndNormalizeTimestamps() throws Exception {
        // PUT 允许已过期 Key 原样回传历史过期时间，并截断至秒
        when(apiKeyService.updateApiKey(eq(100L), eq(2001L), eq(9002L), any())).thenReturn(Boolean.TRUE);
        mvc.perform(put("/openapi/v1/tenants/2001/api-keys/9002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"legacy-renamed\",\"expiresAt\":\"2020-05-01T08:00:00.456+08:00\",\"rpm\":30}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.apiKeyId").value("9002"))
                .andExpect(jsonPath("$.data.updated").value(true));

        ArgumentCaptor<ApiKeyUpdateReqDTO> updateCaptor = ArgumentCaptor.forClass(ApiKeyUpdateReqDTO.class);
        verify(apiKeyService).updateApiKey(eq(100L), eq(2001L), eq(9002L), updateCaptor.capture());
        assertEquals(Instant.parse("2020-05-01T00:00:00Z"), updateCaptor.getValue().getExpiresAt().toInstant());

        // CostLimitPatch 传 JSON 数字应解包为精确 A000604
        mvc.perform(put("/openapi/v1/tenants/2001/api-keys/9002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bad-cost\",\"costLimit\":{\"enabled\":true,\"dailyLimitFen\":100}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(CostBudgetErrorCodeEnum.INVALID_CONFIG.code()));

        // DELETE 吊销
        when(apiKeyService.revokeApiKey(100L, 2001L, 9002L)).thenReturn(Boolean.TRUE);
        mvc.perform(delete("/openapi/v1/tenants/2001/api-keys/9002"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.removed").value(true))
                .andExpect(jsonPath("$.data.tenantId").value("2001"))
                .andExpect(jsonPath("$.data.apiKeyId").value("9002"));

        // GET cost-status 归一化整点缺秒与纳秒时间
        ApiKeyCostStatusRespDTO rawStatus = new ApiKeyCostStatusRespDTO(
                "9001",
                new CostLimitConfig(true, "1000", null, null, "1"),
                "CNY",
                "Asia/Shanghai",
                "2026-12-25T10:00:00.123456789+08:00",
                "COMPLETE",
                "LIMITED",
                "2026-12-26T00:00+08:00",
                List.of(new ApiKeyCostStatusRespDTO.PeriodStatus(
                        "daily", "2026-12-25T00:00+08:00", "2026-12-26T00:00+08:00",
                        "1000", "1000", "0", true, true, "10", "0", "0", "0")),
                List.of(new ApiKeyCostStatusRespDTO.Hit("API_KEY", "daily", "2026-12-26T00:00+08:00")));
        when(apiKeyService.costStatus(100L, 2001L, 9001L)).thenReturn(rawStatus);

        mvc.perform(get("/openapi/v1/tenants/2001/api-keys/9001/cost-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.apiKeyId").value("9001"))
                .andExpect(jsonPath("$.data.asOf").value("2026-12-25T10:00:00+08:00"))
                .andExpect(jsonPath("$.data.retryAt").value("2026-12-26T00:00:00+08:00"))
                .andExpect(jsonPath("$.data.periods[0].periodStart").value("2026-12-25T00:00:00+08:00"))
                .andExpect(jsonPath("$.data.periods[0].periodEnd").value("2026-12-26T00:00:00+08:00"))
                .andExpect(jsonPath("$.data.limits[0].periodEnd").value("2026-12-26T00:00:00+08:00"));
    }

    @Test
    void mapsDomainPlanAndMasked5xxErrorsToRealHttpStatuses() throws Exception {
        // 防枚举：未加入租户归一为 404 B000300
        when(apiKeyService.listApiKeys(100L, 9999L, 1, 20))
                .thenThrow(new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED));
        mvc.perform(get("/openapi/v1/tenants/9999/api-keys"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("B000300"))
                .andExpect(jsonPath("$.message").value("目标租户不存在或无权访问"));

        // 套餐配额上限 -> 403
        when(apiKeyService.createApiKey(eq(100L), eq(2001L), any()))
                .thenThrow(new ClientException(TenantPlanErrorCodeEnum.PLAN_API_KEY_LIMIT_EXCEEDED));
        mvc.perform(post("/openapi/v1/tenants/2001/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"over-quota\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(TenantPlanErrorCodeEnum.PLAN_API_KEY_LIMIT_EXCEEDED.code()));

        // 已吊销不可更新 -> 409
        when(apiKeyService.updateApiKey(eq(100L), eq(2001L), eq(9003L), any()))
                .thenThrow(new ClientException(ApiKeyErrorCodeEnum.API_KEY_CAN_NOT_UPDATE));
        mvc.perform(put("/openapi/v1/tenants/2001/api-keys/9003")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"revoked\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiKeyErrorCodeEnum.API_KEY_CAN_NOT_UPDATE.code()));

        // 500 底层错误必须脱敏为枚举安全文案
        when(apiKeyService.createApiKey(eq(100L), eq(2001L), any()))
                .thenThrow(new ServerException("jdbc:mysql://internal-secret", ApiKeyErrorCodeEnum.API_KEY_CREATE_FAILED));
        mvc.perform(post("/openapi/v1/tenants/2001/api-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"db-fail\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(ApiKeyErrorCodeEnum.API_KEY_CREATE_FAILED.code()))
                .andExpect(jsonPath("$.message").value(ApiKeyErrorCodeEnum.API_KEY_CREATE_FAILED.message()));

        // 503 预算服务不可用必须脱敏
        when(apiKeyService.costStatus(100L, 2001L, 9001L))
                .thenThrow(new ServerException("redis cluster timeout 10.0.0.5", CostBudgetErrorCodeEnum.UNAVAILABLE));
        mvc.perform(get("/openapi/v1/tenants/2001/api-keys/9001/cost-status"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(CostBudgetErrorCodeEnum.UNAVAILABLE.code()))
                .andExpect(jsonPath("$.message").value(CostBudgetErrorCodeEnum.UNAVAILABLE.message()));
    }
}
