package com.yonagi.verse.modules.openapi.web;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.GlobalExceptionHandler;
import com.yonagi.verse.modules.openapi.api.OpenApiErrorCodeEnum;
import com.yonagi.verse.modules.openapi.service.OpenApiKeyService;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyCreateRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyItemRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyPageRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyRenameRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiScopeCatalogRespDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OpenApiKeyControllerTest {

    private OpenApiKeyService openApiKeyService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        openApiKeyService = mock(OpenApiKeyService.class);
        mvc = MockMvcBuilders.standaloneSetup(new OpenApiKeyController(openApiKeyService))
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        UserContextHolder.set(new UserContext().setUserId(42L).setUsername("alice"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void createKeyReturnsNoStoreHeadersAndOneTimeSecret() throws Exception {
        OpenApiKeyCreateRespDTO created = new OpenApiKeyCreateRespDTO();
        created.setOpenApiKeyId("1001");
        created.setName("CI Deploy");
        created.setSecretKey("vok_" + "a".repeat(64));
        created.setMaskedKey("vok_aaaaaa...aaaa");
        created.setExpiryPolicy("THREE_MONTHS");
        created.setExpiresAt("2027-03-25T12:00:00+08:00");
        created.setCreatedAt("2026-12-25T12:00:00+08:00");
        when(openApiKeyService.createKey(eq(42L), any())).thenReturn(created);

        mvc.perform(post("/api/v1/openapi-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"CI Deploy\",\"expiryPolicy\":\"THREE_MONTHS\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.openApiKeyId").value("1001"))
                .andExpect(jsonPath("$.data.secretKey").value("vok_" + "a".repeat(64)))
                .andExpect(jsonPath("$.data.maskedKey").value("vok_aaaaaa...aaaa"));

        verify(openApiKeyService).createKey(eq(42L), any());
    }

    @Test
    void createKeyRejectsBlankNameAndOverlongName() throws Exception {
        mvc.perform(post("/api/v1/openapi-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"   \",\"expiryPolicy\":\"ONE_MONTH\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A000001"));

        String tooLong = "x".repeat(65);
        mvc.perform(post("/api/v1/openapi-keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + tooLong + "\",\"expiryPolicy\":\"ONE_MONTH\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A000001"));

        verifyNoInteractions(openApiKeyService);
    }

    @Test
    void listKeysUsesDefaultsAndReturnsMaskedMetadata() throws Exception {
        OpenApiKeyItemRespDTO item = new OpenApiKeyItemRespDTO();
        item.setOpenApiKeyId("1001");
        item.setName("Automation");
        item.setMaskedKey("vok_123456...abcd");
        item.setStatus("ACTIVE");
        item.setExpiryPolicy("NEVER");
        item.setCreatedAt("2026-12-25T12:00:00+08:00");

        OpenApiKeyPageRespDTO page = new OpenApiKeyPageRespDTO();
        page.setPage(1);
        page.setPageSize(20);
        page.setTotal(1L);
        page.setTotalPages(1L);
        page.setActiveCount(1L);
        page.setMaxActiveLimit(20);
        page.setItems(List.of(item));

        when(openApiKeyService.listKeys(42L, 1, 20, "ALL")).thenReturn(page);

        mvc.perform(get("/api/v1/openapi-keys"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.activeCount").value(1))
                .andExpect(jsonPath("$.data.maxActiveLimit").value(20))
                .andExpect(jsonPath("$.data.items[0].openApiKeyId").value("1001"))
                .andExpect(jsonPath("$.data.items[0].maskedKey").value("vok_123456...abcd"))
                .andExpect(jsonPath("$.data.items[0].secretKey").doesNotExist());

        verify(openApiKeyService).listKeys(42L, 1, 20, "ALL");
    }

    @Test
    void renameAndRevokeDelegateAndPropagateBusinessErrors() throws Exception {
        OpenApiKeyRenameRespDTO renamed = new OpenApiKeyRenameRespDTO();
        renamed.setOpenApiKeyId("1001");
        renamed.setName("New Name");
        when(openApiKeyService.renameKey(eq(42L), eq(1001L), any())).thenReturn(renamed);

        mvc.perform(post("/api/v1/openapi-keys/1001/rename")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"New Name\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.name").value("New Name"));

        mvc.perform(post("/api/v1/openapi-keys/1001/rename")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A000001"));

        when(openApiKeyService.revokeKey(42L, 1001L)).thenReturn(Boolean.TRUE);
        mvc.perform(post("/api/v1/openapi-keys/1001/revoke"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data").value(true));

        when(openApiKeyService.revokeKey(42L, 9999L))
                .thenThrow(new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_NOT_FOUND));
        mvc.perform(post("/api/v1/openapi-keys/9999/revoke"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(OpenApiErrorCodeEnum.OPENAPI_KEY_NOT_FOUND.code()));
    }

    @Test
    void listScopeCatalogReturnsAuthoritativeScopesAndPresets() throws Exception {
        OpenApiScopeCatalogRespDTO catalog = new OpenApiScopeCatalogRespDTO(
                List.of(new OpenApiScopeCatalogRespDTO.ScopeItemDTO(
                        "tenant:read", "tenant", "租户与成员只读", "desc", false)),
                List.of(new OpenApiScopeCatalogRespDTO.PresetDTO(
                        "READ_ONLY_MONITOR", "只读观测", "desc", List.of("tenant:read"))),
                20);
        when(openApiKeyService.listScopeCatalog()).thenReturn(catalog);

        mvc.perform(get("/api/v1/openapi-keys/scopes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.maxAllowedTenants").value(20))
                .andExpect(jsonPath("$.data.scopes[0].code").value("tenant:read"))
                .andExpect(jsonPath("$.data.presets[0].code").value("READ_ONLY_MONITOR"));
    }
}
