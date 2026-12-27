package com.yonagi.verse.modules.llm.web.openapi;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.OpenApiExceptionHandler;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import com.yonagi.verse.common.web.OpenApiRequestIds;
import com.yonagi.verse.common.web.OpenApiResponseAdvice;
import com.yonagi.verse.modules.apikey.web.openapi.ApiKeyOpenApiErrorStatusContributor;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.domain.LlmAuditErrorCodeEnum;
import com.yonagi.verse.modules.llm.service.LlmAuditService;
import com.yonagi.verse.modules.llm.service.LlmManageService;
import com.yonagi.verse.modules.llm.web.dto.LlmAuditDetailRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmAuditListRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceInfoRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceListRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceUpdateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.TagInfoRespDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmAuditDetailRespDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmAuditItemRespDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmServiceCreateReqDTO;
import com.yonagi.verse.modules.llm.web.openapi.dto.OpenApiLlmServicePatchReqDTO;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.web.openapi.TenantOpenApiErrorStatusContributor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证 LLM 服务治理（7 个）与调用审计（2 个）开放平台控制器契约、脱敏 {@code toString()} 与多域错误码映射。
 */
class LlmOpenApiControllersMockMvcTest {

    private LlmManageService llmManageService;
    private LlmAuditService llmAuditService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        llmManageService = mock(LlmManageService.class);
        llmAuditService = mock(LlmAuditService.class);
        OpenApiHttpStatusMapper statusMapper = new OpenApiHttpStatusMapper(List.of(
                new TenantOpenApiErrorStatusContributor(),
                new ApiKeyOpenApiErrorStatusContributor(),
                new LlmOpenApiErrorStatusContributor()));
        mvc = MockMvcBuilders.standaloneSetup(
                        new LlmServiceOpenApiController(llmManageService),
                        new LlmAuditOpenApiController(llmAuditService))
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
    void llmTagAndServiceCrudAndToggleEndpointsFollowOpenApiContracts() throws Exception {
        // #11 GET /openapi/v1/llm/tags
        TagInfoRespDTO tag = new TagInfoRespDTO();
        tag.setCode("reasoning");
        tag.setDisplayName("推理");
        when(llmManageService.listTags()).thenReturn(List.of(tag));
        mvc.perform(get("/openapi/v1/llm/tags"))
                .andExpect(status().isOk())
                .andExpect(header().exists(OpenApiRequestIds.HEADER_NAME))
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data[0].code").value("reasoning"));

        // #12 GET /openapi/v1/tenants/{tenantId}/llm-services
        LlmServiceListRespDTO.LlmServiceInfo item = new LlmServiceListRespDTO.LlmServiceInfo()
                .setServiceId(8001L)
                .setName("gpt-4o")
                .setModelName("gpt-4o-2024-11-20")
                .setProvider("openai")
                .setStatus(1)
                .setCreatedByUsername("alice")
                .setTagCodes(List.of("reasoning"))
                .setBillingStatus("TOKEN")
                .setCurrency("CNY");
        when(llmManageService.listLlmService(100L, 2001L, 1, 20, "gpt", "reasoning"))
                .thenReturn(new LlmServiceListRespDTO()
                        .setServiceInfoList(List.of(item))
                        .setTotal(1L).setTotalPages(1L).setPage(1).setPageSize(20));

        mvc.perform(get("/openapi/v1/tenants/2001/llm-services")
                        .param("keyword", "gpt")
                        .param("tagCodes", "reasoning"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].serviceId").value("8001"))
                .andExpect(jsonPath("$.data.items[0].status").value("ENABLED"))
                .andExpect(jsonPath("$.data.items[0].enabled").value(true));

        mvc.perform(get("/openapi/v1/tenants/2001/llm-services").param("size", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(LlmManageErrorCodeEnum.PAGINATION_PARAM_INVALID.code()));

        // #13 GET /openapi/v1/tenants/{tenantId}/llm-services/{serviceId}
        LlmServiceInfoRespDTO detail = sampleDetail(8001L, 8002L);
        when(llmManageService.getLlmInfo(100L, 2001L, 8001L)).thenReturn(detail);
        mvc.perform(get("/openapi/v1/tenants/2001/llm-services/8001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.serviceId").value("8001"))
                .andExpect(jsonPath("$.data.fallbackServiceId").value("8002"))
                .andExpect(jsonPath("$.data.maskedApiKey").value("sk-****9999"))
                .andExpect(jsonPath("$.data.createdAt").value("2026-12-25T10:00:00+08:00"));

        // #14 POST /openapi/v1/tenants/{tenantId}/llm-services -> 201 Created (positive rpm/tpm & zero normalization)
        when(llmManageService.addLlmServiceForOpenApi(eq(100L), eq(2001L), any())).thenReturn(detail);
        mvc.perform(post("/openapi/v1/tenants/2001/llm-services")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"gpt-4o\",\"provider\":\"openai\",\"apiUrl\":\"https://api.openai.com/v1\","
                                + "\"apiKey\":\"sk-plain\",\"modelName\":\"gpt-4o\",\"rpm\":120,\"tpm\":50000}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.serviceId").value("8001"))
                .andExpect(jsonPath("$.data.maskedApiKey").value("sk-****9999"));

        mvc.perform(post("/openapi/v1/tenants/2001/llm-services")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"gpt-4o\",\"provider\":\"openai\",\"apiUrl\":\"https://api.openai.com/v1\","
                                + "\"apiKey\":\"sk-plain\",\"modelName\":\"gpt-4o\",\"rpm\":0,\"tpm\":0}"))
                .andExpect(status().isCreated());

        // #15 PATCH /openapi/v1/tenants/{tenantId}/llm-services/{serviceId} (fallbackServiceId="0" 清除)
        when(llmManageService.updateLlmServiceForOpenApi(eq(100L), eq(2001L), eq(8001L), any())).thenReturn(detail);
        mvc.perform(patch("/openapi/v1/tenants/2001/llm-services/8001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"description\":\"new-desc\",\"fallbackServiceId\":\"0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.serviceId").value("8001"));

        ArgumentCaptor<LlmServiceUpdateReqDTO> patchCaptor = ArgumentCaptor.forClass(LlmServiceUpdateReqDTO.class);
        verify(llmManageService).updateLlmServiceForOpenApi(eq(100L), eq(2001L), eq(8001L), patchCaptor.capture());
        assertEquals(0L, patchCaptor.getValue().getFallbackServiceId());

        // 省略 fallbackServiceId (null) 放行，超出 Long.MAX_VALUE 的 19 位数字拒绝为 LLM_FALLBACK_INVALID
        LlmServiceInfoRespDTO disabledDetail = sampleDetail(8001L, null);
        disabledDetail.setStatus(0);
        when(llmManageService.updateLlmServiceForOpenApi(eq(100L), eq(2001L), eq(8001L), any()))
                .thenReturn(disabledDetail);
        mvc.perform(patch("/openapi/v1/tenants/2001/llm-services/8001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"description\":\"no-fallback\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISABLED"))
                .andExpect(jsonPath("$.data.enabled").value(false));

        mvc.perform(patch("/openapi/v1/tenants/2001/llm-services/8001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fallbackServiceId\":\"9999999999999999999\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(LlmManageErrorCodeEnum.LLM_FALLBACK_INVALID.code()));

        // 非数字与负数 fallbackServiceId 拒绝 -> 400
        mvc.perform(patch("/openapi/v1/tenants/2001/llm-services/8001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fallbackServiceId\":\"abc\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("A000001"));
        mvc.perform(patch("/openapi/v1/tenants/2001/llm-services/8001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fallbackServiceId\":\"-1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("A000001"));

        // 禁用态列表项与空列表渲染
        LlmServiceListRespDTO.LlmServiceInfo disabledItem = new LlmServiceListRespDTO.LlmServiceInfo()
                .setServiceId(8003L).setName("disabled-m").setStatus(0);
        when(llmManageService.listLlmService(100L, 2001L, 1, 20, null, null))
                .thenReturn(new LlmServiceListRespDTO()
                        .setServiceInfoList(List.of(disabledItem))
                        .setTotal(1L).setTotalPages(1L).setPage(1).setPageSize(20));
        mvc.perform(get("/openapi/v1/tenants/2001/llm-services"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].status").value("DISABLED"))
                .andExpect(jsonPath("$.data.items[0].enabled").value(false));

        // #16/#17 disable & enable
        when(llmManageService.disableLlmService(100L, 2001L, 8001L)).thenReturn(Boolean.TRUE);
        mvc.perform(post("/openapi/v1/tenants/2001/llm-services/8001/disable"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.serviceId").value("8001"))
                .andExpect(jsonPath("$.data.enabled").value(false));

        when(llmManageService.enableLlmService(100L, 2001L, 8001L)).thenReturn(Boolean.TRUE);
        mvc.perform(post("/openapi/v1/tenants/2001/llm-services/8001/enable"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.serviceId").value("8001"))
                .andExpect(jsonPath("$.data.enabled").value(true));
    }

    @Test
    void llmAuditEndpointsAndSensitiveDtoToStringMaskingWorkCorrectly() throws Exception {
        LlmAuditListRespDTO.LlmAuditInfo row = new LlmAuditListRespDTO.LlmAuditInfo()
                .setId(7001L)
                .setRequestId("req-1")
                .setUserId(100L)
                .setUsername("alice")
                .setModel("gpt-4o")
                .setPromptPreview("hello")
                .setResponsePreview("world")
                .setTotalTokens(20)
                .setStatus("SUCCESS")
                .setCreateTime(Date.from(Instant.parse("2026-12-25T02:00:00Z")));
        when(llmAuditService.listAudit(any(UserContext.class), eq(2001L), eq(1), eq(20), eq(100L)))
                .thenReturn(new LlmAuditListRespDTO().setAuditList(List.of(row))
                        .setTotal(1L).setTotalPages(1L).setPage(1).setPageSize(20));

        // #18 GET /openapi/v1/tenants/{tenantId}/llm-audits
        mvc.perform(get("/openapi/v1/tenants/2001/llm-audits").param("userId", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].auditId").value("7001"))
                .andExpect(jsonPath("$.data.items[0].userId").value("100"))
                .andExpect(jsonPath("$.data.items[0].createdAt").value("2026-12-25T10:00:00+08:00"));

        mvc.perform(get("/openapi/v1/tenants/2001/llm-audits").param("page", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(LlmAuditErrorCodeEnum.AUDIT_PAGINATION_PARAM_INVALID.code()));

        // #19 GET /openapi/v1/tenants/{tenantId}/llm-audits/{auditId}
        LlmAuditDetailRespDTO detail = new LlmAuditDetailRespDTO();
        detail.setId(7001L);
        detail.setRequestId("req-1");
        detail.setUserId(100L);
        detail.setUsername("alice");
        detail.setModel("gpt-4o");
        detail.setPromptPreview("hello");
        detail.setResponsePreview("world");
        detail.setPrompt("full-prompt");
        detail.setResponse("full-response");
        detail.setStatus("SUCCESS");
        detail.setCreateTime(Date.from(Instant.parse("2026-12-25T02:00:00Z")));
        when(llmAuditService.getAuditDetail(any(UserContext.class), eq(2001L), eq(7001L))).thenReturn(detail);

        mvc.perform(get("/openapi/v1/tenants/2001/llm-audits/7001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.auditId").value("7001"))
                .andExpect(jsonPath("$.data.prompt").value("full-prompt"))
                .andExpect(jsonPath("$.data.response").value("full-response"))
                .andExpect(jsonPath("$.data.createdAt").value("2026-12-25T10:00:00+08:00"));

        // 强制检查所有敏感 OpenAPI DTO 的 toString() 绝不泄露密钥或 Prompt/Response
        OpenApiLlmServiceCreateReqDTO createDto = new OpenApiLlmServiceCreateReqDTO();
        createDto.setApiKey("sk-create-secret");
        assertFalse(createDto.toString().contains("sk-create-secret"));

        OpenApiLlmServicePatchReqDTO patchDto = new OpenApiLlmServicePatchReqDTO();
        patchDto.setApiKey("sk-patch-secret");
        assertFalse(patchDto.toString().contains("sk-patch-secret"));

        OpenApiLlmAuditItemRespDTO itemDto = new OpenApiLlmAuditItemRespDTO();
        itemDto.setPromptPreview("secret-prompt-preview");
        itemDto.setResponsePreview("secret-response-preview");
        assertFalse(itemDto.toString().contains("secret-prompt-preview"));
        assertFalse(itemDto.toString().contains("secret-response-preview"));

        OpenApiLlmAuditDetailRespDTO detailDto = new OpenApiLlmAuditDetailRespDTO();
        detailDto.setPrompt("secret-full-prompt");
        detailDto.setResponse("secret-full-response");
        detailDto.setPromptPreview("secret-prompt-preview");
        detailDto.setResponsePreview("secret-response-preview");
        assertFalse(detailDto.toString().contains("secret-full-prompt"));
        assertFalse(detailDto.toString().contains("secret-full-response"));
        assertFalse(detailDto.toString().contains("secret-prompt-preview"));
        assertFalse(detailDto.toString().contains("secret-response-preview"));
    }

    @Test
    void mapsLlmTenantPlanErrorsAndSanitizes5xxMessages() throws Exception {
        // 404 防枚举
        when(llmManageService.getLlmInfo(100L, 9999L, 1L))
                .thenThrow(new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED));
        mvc.perform(get("/openapi/v1/tenants/9999/llm-services/1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("B000300"))
                .andExpect(jsonPath("$.message").value("目标租户不存在或无权访问"));

        // 403 套餐模型上限
        when(llmManageService.addLlmServiceForOpenApi(eq(100L), eq(2001L), any()))
                .thenThrow(new ClientException(TenantPlanErrorCodeEnum.PLAN_LLM_SERVICE_LIMIT_EXCEEDED));
        mvc.perform(post("/openapi/v1/tenants/2001/llm-services")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"m1\",\"provider\":\"openai\",\"modelName\":\"gpt-4o\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(TenantPlanErrorCodeEnum.PLAN_LLM_SERVICE_LIMIT_EXCEEDED.code()));

        // 409 状态冲突
        when(llmManageService.disableLlmService(100L, 2001L, 8001L))
                .thenThrow(new ClientException(LlmManageErrorCodeEnum.LLM_HAS_BEEN_DISABLED));
        mvc.perform(post("/openapi/v1/tenants/2001/llm-services/8001/disable"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(LlmManageErrorCodeEnum.LLM_HAS_BEEN_DISABLED.code()));

        // 404 审计记录不存在或越权
        when(llmAuditService.getAuditDetail(any(UserContext.class), eq(2001L), eq(7099L)))
                .thenThrow(new ClientException(LlmAuditErrorCodeEnum.AUDIT_LOG_NOT_FOUND));
        mvc.perform(get("/openapi/v1/tenants/2001/llm-audits/7099"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(LlmAuditErrorCodeEnum.AUDIT_LOG_NOT_FOUND.code()));

        // 500 & 503 强制安全脱敏文案
        when(llmManageService.enableLlmService(100L, 2001L, 8001L))
                .thenThrow(new ServerException("internal sql error", LlmManageErrorCodeEnum.LLM_ENABLE_FAILED));
        mvc.perform(post("/openapi/v1/tenants/2001/llm-services/8001/enable"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(LlmManageErrorCodeEnum.LLM_ENABLE_FAILED.code()))
                .andExpect(jsonPath("$.message").value(LlmManageErrorCodeEnum.LLM_ENABLE_FAILED.message()));

        when(llmAuditService.getAuditDetail(any(UserContext.class), eq(2001L), eq(7002L)))
                .thenThrow(new ServerException("s3://internal-bucket/secret timeout", LlmAuditErrorCodeEnum.AUDIT_S3_READ_FAILED));
        mvc.perform(get("/openapi/v1/tenants/2001/llm-audits/7002"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(LlmAuditErrorCodeEnum.AUDIT_S3_READ_FAILED.code()))
                .andExpect(jsonPath("$.message").value(LlmAuditErrorCodeEnum.AUDIT_S3_READ_FAILED.message()));
    }

    private LlmServiceInfoRespDTO sampleDetail(Long serviceId, Long fallbackId) {
        LlmServiceInfoRespDTO dto = new LlmServiceInfoRespDTO();
        dto.setServiceId(serviceId);
        dto.setName("gpt-4o");
        dto.setProvider("openai");
        dto.setApiUrl("https://api.openai.com/v1");
        dto.setApiKey("sk-****9999");
        dto.setCredentialMode("API_KEY");
        dto.setModelName("gpt-4o");
        dto.setStatus(1);
        dto.setFallbackServiceId(fallbackId);
        dto.setCreatedByUsername("alice");
        dto.setCreateTime(Date.from(Instant.parse("2026-12-25T02:00:00Z")));
        return dto;
    }
}
