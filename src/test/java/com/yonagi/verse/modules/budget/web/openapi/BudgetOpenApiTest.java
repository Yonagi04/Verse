package com.yonagi.verse.modules.budget.web.openapi;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.util.BudgetPeriodResolver;
import com.yonagi.verse.common.web.OpenApiExceptionHandler;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import com.yonagi.verse.common.web.OpenApiResponseAdvice;
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.api.CostBudgetErrorCodeEnum;
import com.yonagi.verse.modules.apikey.api.CostLimitConfig;
import com.yonagi.verse.modules.apikey.api.CostLimitPatch;
import com.yonagi.verse.modules.apikey.web.openapi.ApiKeyOpenApiErrorStatusContributor;
import com.yonagi.verse.modules.budget.domain.UserCostAlertErrorCode;
import com.yonagi.verse.modules.budget.infra.entity.TenantCostBudgetDO;
import com.yonagi.verse.modules.budget.infra.mapper.TenantCostBudgetMapper;
import com.yonagi.verse.modules.budget.service.CostNotificationReadinessService;
import com.yonagi.verse.modules.budget.service.LlmCostBudgetConfigurationService;
import com.yonagi.verse.modules.budget.service.TenantCostBudgetConfigurationService;
import com.yonagi.verse.modules.budget.service.TenantCostBudgetLedger;
import com.yonagi.verse.modules.budget.service.TenantSettingsConfirmationService;
import com.yonagi.verse.modules.budget.service.useralert.UserCostAlertQueryService;
import com.yonagi.verse.modules.budget.service.useralert.UserCostAlertSettingsService;
import com.yonagi.verse.modules.budget.web.dto.CostNotificationReadinessRespDTO;
import com.yonagi.verse.modules.budget.web.dto.LlmCostStatusRespDTO;
import com.yonagi.verse.modules.budget.web.dto.TenantCostStatusRespDTO;
import com.yonagi.verse.modules.budget.web.dto.UserCostAlertSettingsRespDTO;
import com.yonagi.verse.modules.llm.api.CostBudgetDecision;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.api.TenantSettingsPort;
import com.yonagi.verse.modules.tenant.web.openapi.TenantOpenApiErrorStatusContributor;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BudgetOpenApiTest {

    private TenantCostBudgetConfigurationService tenantBudgetService;
    private LlmCostBudgetConfigurationService llmBudgetService;
    private CostNotificationReadinessService readinessService;
    private UserCostAlertQueryService userAlertQueryService;
    private UserCostAlertSettingsService userAlertSettingsService;
    private MockMvc mvc;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), "tenant-budget-openapi-test"),
                TenantCostBudgetDO.class);
    }

    @BeforeEach
    void setUp() {
        tenantBudgetService = mock(TenantCostBudgetConfigurationService.class);
        llmBudgetService = mock(LlmCostBudgetConfigurationService.class);
        readinessService = mock(CostNotificationReadinessService.class);
        userAlertQueryService = mock(UserCostAlertQueryService.class);
        userAlertSettingsService = mock(UserCostAlertSettingsService.class);

        OpenApiHttpStatusMapper statusMapper = new OpenApiHttpStatusMapper(List.of(
                new ApiKeyOpenApiErrorStatusContributor(),
                new BudgetOpenApiErrorStatusContributor(),
                new TenantOpenApiErrorStatusContributor()));

        mvc = MockMvcBuilders.standaloneSetup(
                        new TenantBudgetOpenApiController(tenantBudgetService, readinessService),
                        new LlmBudgetOpenApiController(llmBudgetService, readinessService),
                        new UserCostAlertOpenApiController(userAlertQueryService, userAlertSettingsService))
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver())
                .setControllerAdvice(new OpenApiExceptionHandler(statusMapper), new OpenApiResponseAdvice())
                .build();

        UserContextHolder.set(new UserContext().setUserId(42L).setUsername("alice"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void tenantBudgetServiceEnforcesEmptyPatchSingleStepConfirmAndBumpedSettingsVersion() {
        TenantSettingsPort settingsPort = mock(TenantSettingsPort.class);
        TenantCostBudgetMapper mapper = mock(TenantCostBudgetMapper.class);
        TenantCostBudgetLedger ledger = mock(TenantCostBudgetLedger.class);
        TenantSettingsConfirmationService confirmSvc = mock(TenantSettingsConfirmationService.class);
        BudgetPeriodResolver resolver = mock(BudgetPeriodResolver.class);
        TenantActivityPort activityPort = mock(TenantActivityPort.class);

        TenantCostBudgetConfigurationService realSvc = new TenantCostBudgetConfigurationService(
                settingsPort, mapper, ledger, confirmSvc, resolver, activityPort);

        // Empty patch -> 400 INVALID_CONFIG
        assertEquals(CostBudgetErrorCodeEnum.INVALID_CONFIG.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateBudgetForOpenApi(42L, 2001L, "0", null, null, true)).getErrorCode());

        TenantSettingsPort.LockedTenantSettingsOpenApi locked = new TenantSettingsPort.LockedTenantSettingsOpenApi(
                2001L, "Acme", "TEAM", TenantPlanTier.PREMIUM, 5L, 1, "ADMIN");
        when(settingsPort.lockTenantForSettingsOpenApi(42L, 2001L, true)).thenReturn(locked);

        TenantCostBudgetDO current = new TenantCostBudgetDO();
        current.setId(1L);
        current.setTenantId(2001L);
        current.setCostLimitEnabled(false);
        current.setWarningEnabled(false);
        current.setWarningThresholdPercent(80);
        current.setWarningChannels("[]");
        current.setConfigVersion(2L);
        when(ledger.lock(2001L)).thenReturn(current);

        CostLimitPatch enableMonthly = new CostLimitPatch();
        enableMonthly.setEnabled(JsonNodeFactory.instance.booleanNode(true));
        enableMonthly.setMonthlyLimitFen(JsonNodeFactory.instance.textNode("10000"));

        // Stale expectedVersion -> 409 VERSION_CONFLICT
        assertEquals(CostBudgetErrorCodeEnum.VERSION_CONFLICT.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateBudgetForOpenApi(42L, 2001L, "1", enableMonthly, null, true)).getErrorCode());

        // Missing acknowledgeImmediateLimit -> 409 BUDGET_CONFIRMATION_REQUIRED (A000612)
        when(ledger.preview(any())).thenReturn(new CostBudgetDecision(List.of(), false));
        assertEquals(CostBudgetErrorCodeEnum.BUDGET_CONFIRMATION_REQUIRED.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateBudgetForOpenApi(42L, 2001L, "2", enableMonthly, null, false)).getErrorCode());
        verify(mapper, never()).update(any());

        // With acknowledgeImmediateLimit=true -> bumps settingsVersion from 5 to 6 and passes "6" into snapshot
        when(resolver.now()).thenReturn(Instant.parse("2026-12-26T04:00:00Z"));
        when(resolver.local(any())).thenReturn(LocalDateTime.of(2026, 12, 26, 12, 0));
        when(ledger.snapshot(any(), eq("6"))).thenReturn(sampleTenantFull("6"));

        TenantCostStatusRespDTO.Full saved = realSvc.updateBudgetForOpenApi(42L, 2001L, "2", enableMonthly, null, true);
        assertEquals("6", saved.observedSettingsVersion());
        verify(settingsPort).bumpSettingsVersion(2001L, 5L, 6L);
        verify(activityPort).record(eq(2001L), any());
        verify(ledger).capture(any());

        // Idempotent no-op when target equals current (even if expectedVersion differs from old retry)
        current.setCostLimitEnabled(true);
        current.setMonthlyLimitFen(new BigDecimal("10000"));
        when(ledger.snapshot(current, "5")).thenReturn(sampleTenantFull("5"));
        TenantCostStatusRespDTO.Full noop = realSvc.updateBudgetForOpenApi(42L, 2001L, "99", enableMonthly, null, false);
        assertEquals("5", noop.observedSettingsVersion());
    }

    @Test
    void llmBudgetUpdateForOpenApiSupportsWarningOnlyUpdateAndIdempotentNoOp() throws Exception {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), "llm-budget-openapi-test"),
                com.yonagi.verse.modules.budget.infra.entity.LlmCostBudgetDO.class);
        var mapper = mock(com.yonagi.verse.modules.budget.infra.mapper.LlmCostBudgetMapper.class);
        var modelRead = mock(com.yonagi.verse.modules.llm.api.LlmModelReadPort.class);
        var pricing = mock(com.yonagi.verse.modules.llm.api.PricingConfigurationPort.class);
        var access = mock(com.yonagi.verse.modules.tenant.api.TenantAccessPort.class);
        var ledger = mock(com.yonagi.verse.modules.budget.service.LlmCostBudgetLedger.class);
        var resolver = mock(BudgetPeriodResolver.class);
        var users = mock(com.yonagi.verse.modules.identity.api.UserDirectoryPort.class);

        var realSvc = new LlmCostBudgetConfigurationService(
                mapper, modelRead, pricing, access, ledger, resolver, users);

        when(users.lockActiveUserForShare(42L)).thenReturn(java.util.Optional.of(
                new com.yonagi.verse.modules.identity.api.UserDirectoryPort.UserProfileView(
                        42L, "alice", "Alice", null, 1, 0, null)));
        when(mapper.role(2001L, 42L)).thenReturn("ADMIN");
        when(modelRead.lockActiveService(2001L, 3001L)).thenReturn(true);
        when(pricing.eligible(2001L, 3001L)).thenReturn(true);
        when(resolver.now()).thenReturn(Instant.parse("2026-12-26T04:00:00Z"));
        when(resolver.local(any())).thenReturn(LocalDateTime.of(2026, 12, 26, 12, 0));

        var current = new com.yonagi.verse.modules.budget.infra.entity.LlmCostBudgetDO();
        current.setId(1L);
        current.setTenantId(2001L);
        current.setServiceId(3001L);
        current.setCostLimitEnabled(true);
        current.setDailyLimitFen(new BigDecimal("5000"));
        current.setWarningEnabled(true);
        current.setWarningThresholdPercent(80);
        current.setWarningChannels("[\"IN_APP\"]");
        current.setConfigVersion(3L);
        when(ledger.lock(2001L, 3001L)).thenReturn(current);

        var fullResp = new LlmCostStatusRespDTO.Full(
                "3001", "FULL", new CostLimitConfig(true, "5000", null, null, "4"),
                new LlmCostStatusRespDTO.Warning(false, false, 80, List.of("IN_APP")), true, "CNY", "Asia/Shanghai",
                List.of("API_KEY"), "2026-12-26T12:00+08:00", "READY", "AVAILABLE", null, List.of(), List.of());
        when(ledger.snapshot(any(), eq(true))).thenReturn(fullResp);

        // Empty patch -> 400 INVALID_CONFIG
        assertEquals(CostBudgetErrorCodeEnum.INVALID_CONFIG.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", null, null)).getErrorCode());

        // Warning-only disable (costLimit == null) succeeds without requiring ledger.ready
        var objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var disableWarn = objectMapper.readValue("{\"enabled\":false}",
                com.yonagi.verse.modules.llm.api.CostWarningPatch.class);
        realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", null, disableWarn);
        verify(mapper).update(any());
        verify(ledger).capture(any());

        // Idempotent no-op retry (even with stale expectedVersion) skips DB write
        var sameWarn = objectMapper.readValue("{\"enabled\":true,\"thresholdPercent\":80,\"channels\":[\"IN_APP\"]}",
                com.yonagi.verse.modules.llm.api.CostWarningPatch.class);
        when(ledger.ready(any(), any())).thenReturn(true);
        when(access.requireActiveTenant(2001L)).thenReturn(new com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot(
                2001L, "Acme", "TEAM", TenantPlanTier.PREMIUM, 1L, 42L, 1, null, null, 1, 1, 1));
        realSvc.updateForOpenApi(42L, 2001L, 3001L, "99", null, sameWarn);
        verify(mapper).update(any()); // still 1 call
    }

    @Test
    void controllersStripReconciliationNormalizeTimestampsAndMapErrorCodes() throws Exception {
        // #3 Tenant cost-status strips reconciliation and normalizes timestamps
        when(tenantBudgetService.statusForOpenApi(42L, 2001L)).thenReturn(sampleTenantFull("5"));
        mvc.perform(get("/openapi/v1/tenants/2001/cost-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value("2001"))
                .andExpect(jsonPath("$.data.asOf").value("2026-12-26T12:00:00+08:00"))
                .andExpect(jsonPath("$.data.reconciliation").doesNotExist());

        // #4 Tenant readiness
        when(readinessService.tenantReadiness(42L, 2001L)).thenReturn(new CostNotificationReadinessRespDTO(
                List.of(new CostNotificationReadinessRespDTO.Channel("EMAIL", true, null)),
                new CostNotificationReadinessRespDTO.Administrators(2, 0, 0),
                "2026-12-26T12:00+08:00"));
        mvc.perform(get("/openapi/v1/tenants/2001/cost-notification-readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.asOf").value("2026-12-26T12:00:00+08:00"));

        // #5 PATCH tenant cost-budget missing confirmation -> 409 A000612; nested expectedVersion -> 400
        mvc.perform(patch("/openapi/v1/tenants/2001/cost-budget")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":\"2\",\"costLimit\":{\"expectedVersion\":\"2\",\"enabled\":true}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(CostBudgetErrorCodeEnum.INVALID_CONFIG.code()));

        when(tenantBudgetService.updateBudgetForOpenApi(eq(42L), eq(2001L), eq("2"), any(), any(), eq(false)))
                .thenThrow(new ClientException(CostBudgetErrorCodeEnum.BUDGET_CONFIRMATION_REQUIRED));
        mvc.perform(patch("/openapi/v1/tenants/2001/cost-budget")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":\"2\",\"costLimit\":{\"enabled\":true,\"monthlyLimitFen\":\"10000\"},\"acknowledgeImmediateLimit\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(CostBudgetErrorCodeEnum.BUDGET_CONFIRMATION_REQUIRED.code()));

        // #6-#9 LLM cost-status, batch, PATCH, readiness + non-member masked 404
        LlmCostStatusRespDTO.Full llmFull = new LlmCostStatusRespDTO.Full(
                "3001", "FULL", new CostLimitConfig(true, "5000", null, null, "1"),
                new LlmCostStatusRespDTO.Warning(false, false, 80, List.of()), true, "CNY", "Asia/Shanghai",
                List.of("API_KEY"), "2026-12-26T12:00+08:00", "READY", "AVAILABLE", null, List.of(), List.of());
        when(llmBudgetService.status(42L, 2001L, 3001L)).thenReturn(llmFull);
        mvc.perform(get("/openapi/v1/tenants/2001/llm-services/3001/cost-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.asOf").value("2026-12-26T12:00:00+08:00"));

        when(llmBudgetService.status(42L, 9999L, 3001L))
                .thenThrow(new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED));
        mvc.perform(get("/openapi/v1/tenants/9999/llm-services/3001/cost-status"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(TenantErrorCodeEnum.TENANT_NOT_EXIST.code()));

        when(llmBudgetService.statuses(42L, 2001L, List.of(3001L)))
                .thenReturn(new LlmCostStatusRespDTO.Batch(List.of(llmFull)));
        mvc.perform(get("/openapi/v1/tenants/2001/llm-services/cost-status?serviceIds=3001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].serviceId").value("3001"));

        when(llmBudgetService.updateForOpenApi(eq(42L), eq(2001L), eq(3001L), eq("1"), eq(null), any()))
                .thenReturn(llmFull);
        mvc.perform(patch("/openapi/v1/tenants/2001/llm-services/3001/cost-budget")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":\"1\",\"costWarning\":{\"enabled\":true,\"thresholdPercent\":85,\"channels\":[\"IN_APP\"]}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.serviceId").value("3001"));

        when(readinessService.readiness(42L, 2001L)).thenReturn(new CostNotificationReadinessRespDTO(
                List.of(), new CostNotificationReadinessRespDTO.Administrators(1, 0, 0), "2026-12-26T12:00+08:00"));
        mvc.perform(get("/openapi/v1/tenants/2001/llm-services/cost-notification-readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.asOf").value("2026-12-26T12:00:00+08:00"));

        // #10-#11 User cost alert GET + PUT version conflict 409
        UserCostAlertSettingsRespDTO userAlert = new UserCostAlertSettingsRespDTO(
                new UserCostAlertSettingsRespDTO.Settings("1",
                        new UserCostAlertSettingsRespDTO.PeriodSettings(true, "1000"),
                        new UserCostAlertSettingsRespDTO.PeriodSettings(false, null),
                        List.of("IN_APP")),
                "CNY", "Asia/Shanghai", "2026-12-26", "2026-12-26T12:00+08:00", "READY",
                "2026-12-26T11:55+08:00", 0L, List.of(), List.of());
        when(userAlertQueryService.getSettings(42L)).thenReturn(userAlert);
        mvc.perform(get("/openapi/v1/users/me/cost-alert"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.asOf").value("2026-12-26T12:00:00+08:00"))
                .andExpect(jsonPath("$.data.updatedAt").value("2026-12-26T11:55:00+08:00"));

        when(userAlertSettingsService.replace(eq(42L), any()))
                .thenThrow(new ClientException(UserCostAlertErrorCode.VERSION_CONFLICT));
        mvc.perform(put("/openapi/v1/users/me/cost-alert")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":\"0\",\"daily\":{\"enabled\":false,\"thresholdFen\":null},\"weekly\":{\"enabled\":false,\"thresholdFen\":null},\"channels\":[\"IN_APP\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(UserCostAlertErrorCode.VERSION_CONFLICT.code()));
    }

    private TenantCostStatusRespDTO.Full sampleTenantFull(String settingsVersion) {
        return new TenantCostStatusRespDTO.Full(
                "2001", "FULL", settingsVersion,
                new CostLimitConfig(true, null, null, "10000", "3"),
                new LlmCostStatusRespDTO.Warning(false, false, 80, List.of()),
                "CNY", "Asia/Shanghai", List.of("API_KEY", "PLAYGROUND"),
                "2026-12-26T12:00+08:00", "READY", "AVAILABLE", null,
                List.of(new ApiKeyCostStatusRespDTO.PeriodStatus(
                        "MONTH", "2026-12-01T00:00+08:00", "2027-01-01T00:00+08:00",
                        "10000", "500", "9500", false, false, "10", "0", "0", "0")),
                List.of(),
                new TenantCostStatusRespDTO.Reconciliation(2L, "300"));
    }
}
