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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
                        .content("{\"expectedVersion\":\"0\",\"daily\":{\"enabled\":false,\"thresholdFen\":null},"
                                + "\"weekly\":{\"enabled\":false,\"thresholdFen\":null},\"channels\":[\"IN_APP\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(UserCostAlertErrorCode.VERSION_CONFLICT.code()));
    }

    @Test
    void tenantBudgetStatusForOpenApiMasksNonAdminAndCoversNotReadyAndWarningOnlyUpdate() {
        TenantSettingsPort settingsPort = mock(TenantSettingsPort.class);
        TenantCostBudgetMapper mapper = mock(TenantCostBudgetMapper.class);
        TenantCostBudgetLedger ledger = mock(TenantCostBudgetLedger.class);
        TenantSettingsConfirmationService confirmSvc = mock(TenantSettingsConfirmationService.class);
        BudgetPeriodResolver resolver = mock(BudgetPeriodResolver.class);
        TenantActivityPort activityPort = mock(TenantActivityPort.class);

        TenantCostBudgetConfigurationService realSvc = new TenantCostBudgetConfigurationService(
                settingsPort, mapper, ledger, confirmSvc, resolver, activityPort);

        TenantCostBudgetDO current = new TenantCostBudgetDO();
        current.setId(1L);
        current.setTenantId(2001L);
        current.setCostLimitEnabled(true);
        current.setMonthlyLimitFen(new BigDecimal("10000"));
        current.setWarningEnabled(false);
        current.setWarningThresholdPercent(80);
        current.setWarningChannels("[]");
        current.setConfigVersion(2L);
        when(ledger.lock(2001L)).thenReturn(current);

        // Admin receives Full view
        when(settingsPort.lockTenantForSettingsOpenApi(42L, 2001L, false)).thenReturn(
                new TenantSettingsPort.LockedTenantSettingsOpenApi(
                        2001L, "Acme", "TEAM", TenantPlanTier.PREMIUM, 5L, 1, "ADMIN"));
        when(ledger.snapshot(current, "5")).thenReturn(sampleTenantFull("5"));
        TenantCostStatusRespDTO adminView = realSvc.statusForOpenApi(42L, 2001L);
        assertInstanceOf(TenantCostStatusRespDTO.Full.class, adminView);

        // Non-admin member receives Summary view for AVAILABLE, LIMITED, and UNKNOWN states
        when(settingsPort.lockTenantForSettingsOpenApi(43L, 2001L, false)).thenReturn(
                new TenantSettingsPort.LockedTenantSettingsOpenApi(
                        2001L, "Acme", "TEAM", TenantPlanTier.PREMIUM, 5L, 1, "MEMBER"));

        TenantCostStatusRespDTO.Summary availSummary = assertInstanceOf(
                TenantCostStatusRespDTO.Summary.class, realSvc.statusForOpenApi(43L, 2001L));
        assertEquals("SUMMARY", availSummary.visibility());
        assertNull(availSummary.message());

        when(ledger.snapshot(current, "5")).thenReturn(sampleTenantFullWithState("5", "LIMITED"));
        TenantCostStatusRespDTO.Summary limitedSummary = assertInstanceOf(
                TenantCostStatusRespDTO.Summary.class, realSvc.statusForOpenApi(43L, 2001L));
        assertNotNull(limitedSummary.message());
        assertTrue(limitedSummary.message().contains("达到限额"));

        when(ledger.snapshot(current, "5")).thenReturn(sampleTenantFullWithState("5", "UNKNOWN"));
        TenantCostStatusRespDTO.Summary unknownSummary = assertInstanceOf(
                TenantCostStatusRespDTO.Summary.class, realSvc.statusForOpenApi(43L, 2001L));
        assertNotNull(unknownSummary.message());
        assertTrue(unknownSummary.message().contains("暂不可用"));

        // updateBudgetForOpenApi: null expectedVersion -> VERSION_CONFLICT; preview unavailable -> NOT_READY
        when(settingsPort.lockTenantForSettingsOpenApi(42L, 2001L, true)).thenReturn(
                new TenantSettingsPort.LockedTenantSettingsOpenApi(
                        2001L, "Acme", "TEAM", TenantPlanTier.PREMIUM, 5L, 1, "ADMIN"));
        CostLimitPatch raiseMonthly = new CostLimitPatch();
        raiseMonthly.setMonthlyLimitFen(JsonNodeFactory.instance.textNode("20000"));
        assertEquals(CostBudgetErrorCodeEnum.VERSION_CONFLICT.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateBudgetForOpenApi(42L, 2001L, null, raiseMonthly, null, true))
                        .getErrorCode());

        when(ledger.preview(any())).thenReturn(new CostBudgetDecision(List.of(), true));
        assertEquals(CostBudgetErrorCodeEnum.NOT_READY.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateBudgetForOpenApi(42L, 2001L, "2", raiseMonthly, null, true))
                        .getErrorCode());

        // Warning-only update without changing costLimit skips immediate confirmation
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        try {
            com.yonagi.verse.modules.llm.api.CostWarningPatch warnOnly = om.readValue(
                    "{\"enabled\":true,\"thresholdPercent\":85,\"channels\":[\"IN_APP\"]}",
                    com.yonagi.verse.modules.llm.api.CostWarningPatch.class);
            when(resolver.now()).thenReturn(Instant.parse("2026-12-26T04:00:00Z"));
            when(resolver.local(any())).thenReturn(LocalDateTime.of(2026, 12, 26, 12, 0));
            when(ledger.snapshot(any(), eq("6"))).thenReturn(sampleTenantFull("6"));
            TenantCostStatusRespDTO.Full updated =
                    realSvc.updateBudgetForOpenApi(42L, 2001L, "2", null, warnOnly, false);
            assertEquals("6", updated.observedSettingsVersion());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void llmBudgetUpdateForOpenApiCoversLimitFieldsValidationAndErrorBranches() throws Exception {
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
        when(ledger.ready(any(), any())).thenReturn(true);
        when(resolver.now()).thenReturn(Instant.parse("2026-12-26T04:00:00Z"));
        when(resolver.local(any())).thenReturn(LocalDateTime.of(2026, 12, 26, 12, 0));
        when(access.requireActiveTenant(2001L)).thenReturn(
                new com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot(
                        2001L, "Acme", "TEAM", TenantPlanTier.PREMIUM, 1L, 42L, 1, null, null, 1, 1, 1));

        var current = new com.yonagi.verse.modules.budget.infra.entity.LlmCostBudgetDO();
        current.setId(1L);
        current.setTenantId(2001L);
        current.setServiceId(3001L);
        current.setCostLimitEnabled(false);
        current.setWarningEnabled(false);
        current.setWarningThresholdPercent(80);
        current.setWarningChannels("[]");
        current.setConfigVersion(3L);
        when(ledger.lock(2001L, 3001L)).thenReturn(current);

        var fullResp = new LlmCostStatusRespDTO.Full(
                "3001", "FULL", new CostLimitConfig(true, "1000", "5000", "20000", "4"),
                new LlmCostStatusRespDTO.Warning(false, false, 80, List.of()), true, "CNY", "Asia/Shanghai",
                List.of("API_KEY"), "2026-12-26T12:00+08:00", "READY", "AVAILABLE", null, List.of(), List.of());
        when(ledger.snapshot(any(), eq(true))).thenReturn(fullResp);

        // Full costLimit update (enabled + daily + weekly + monthly) succeeds
        CostLimitPatch fullLimit = new CostLimitPatch();
        fullLimit.setEnabled(JsonNodeFactory.instance.booleanNode(true));
        fullLimit.setDailyLimitFen(JsonNodeFactory.instance.textNode("1000"));
        fullLimit.setWeeklyLimitFen(JsonNodeFactory.instance.textNode("5000"));
        fullLimit.setMonthlyLimitFen(JsonNodeFactory.instance.textNode("20000"));
        assertNotNull(realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", fullLimit, null));
        verify(mapper).update(any());

        // Stale or null expectedVersion -> VERSION_CONFLICT
        assertEquals(CostBudgetErrorCodeEnum.VERSION_CONFLICT.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateForOpenApi(42L, 2001L, 3001L, "2", fullLimit, null)).getErrorCode());
        assertEquals(CostBudgetErrorCodeEnum.VERSION_CONFLICT.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateForOpenApi(42L, 2001L, 3001L, null, fullLimit, null)).getErrorCode());

        // Ineligible pricing when enabling limit -> LLM_PRICE_REQUIRED
        when(pricing.eligible(2001L, 3001L)).thenReturn(false);
        assertEquals(CostBudgetErrorCodeEnum.LLM_PRICE_REQUIRED.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", fullLimit, null)).getErrorCode());
        when(pricing.eligible(2001L, 3001L)).thenReturn(true);

        // Enabled with all limits null -> INVALID_CONFIG
        CostLimitPatch noAmounts = new CostLimitPatch();
        noAmounts.setEnabled(JsonNodeFactory.instance.booleanNode(true));
        assertEquals(CostBudgetErrorCodeEnum.INVALID_CONFIG.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", noAmounts, null)).getErrorCode());

        // Ledger not ready -> NOT_READY
        when(ledger.ready(any(), any())).thenReturn(false);
        assertEquals(CostBudgetErrorCodeEnum.NOT_READY.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", fullLimit, null)).getErrorCode());
        when(ledger.ready(any(), any())).thenReturn(true);

        // Explicit warning enabled without channels -> WARNING_INVALID
        var om = new com.fasterxml.jackson.databind.ObjectMapper();
        var badWarn = om.readValue("{\"enabled\":true,\"channels\":[]}",
                com.yonagi.verse.modules.llm.api.CostWarningPatch.class);
        assertEquals(CostBudgetErrorCodeEnum.WARNING_INVALID.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", fullLimit, badWarn)).getErrorCode());

        // Explicit warning enabled when costLimit disabled -> WARNING_INVALID
        var warnOn = om.readValue("{\"enabled\":true,\"channels\":[\"IN_APP\"]}",
                com.yonagi.verse.modules.llm.api.CostWarningPatch.class);
        assertEquals(CostBudgetErrorCodeEnum.WARNING_INVALID.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", null, warnOn)).getErrorCode());

        // Partial PATCH omitting enabled flags (limit.enabled == null & warning.enabled == null) preserves existing flags
        current.setCostLimitEnabled(true);
        current.setDailyLimitFen(null);
        current.setWeeklyLimitFen(new BigDecimal("5000"));
        current.setMonthlyLimitFen(null);
        current.setWarningEnabled(true);
        current.setWarningThresholdPercent(80);
        current.setWarningChannels("[\"IN_APP\"]");
        CostLimitPatch weeklyOnlyLimit = new CostLimitPatch();
        weeklyOnlyLimit.setWeeklyLimitFen(JsonNodeFactory.instance.textNode("8000"));
        var thresholdOnlyWarn = om.readValue("{\"thresholdPercent\":90}",
                com.yonagi.verse.modules.llm.api.CostWarningPatch.class);
        assertNotNull(realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", weeklyOnlyLimit, thresholdOnlyWarn));

        // Monthly-only limit passes limit presence check
        current.setWeeklyLimitFen(null);
        current.setMonthlyLimitFen(new BigDecimal("20000"));
        CostLimitPatch monthlyOnlyLimit = new CostLimitPatch();
        monthlyOnlyLimit.setMonthlyLimitFen(JsonNodeFactory.instance.textNode("25000"));
        assertNotNull(realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", monthlyOnlyLimit, null));

        // Existing warningEnabled=true with empty channels when enabling limit -> WARNING_INVALID
        current.setCostLimitEnabled(false);
        current.setWarningEnabled(true);
        current.setWarningChannels("[]");
        assertEquals(CostBudgetErrorCodeEnum.WARNING_INVALID.code(),
                assertThrows(ClientException.class,
                        () -> realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", fullLimit, null)).getErrorCode());

        // NOT_READY boundary for onlyWarningOff: empty costLimit {} + warning.enabled=false allowed;
        // any field present in costLimit (enabled / daily / weekly / monthly) + warning.enabled=false rejected as NOT_READY
        current.setCostLimitEnabled(true);
        current.setDailyLimitFen(new BigDecimal("1000"));
        current.setWarningEnabled(true);
        current.setWarningChannels("[\"IN_APP\"]");
        when(ledger.ready(any(), any())).thenReturn(false);
        var warnOff = om.readValue("{\"enabled\":false}",
                com.yonagi.verse.modules.llm.api.CostWarningPatch.class);
        assertNotNull(realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", new CostLimitPatch(), warnOff));

        CostLimitPatch withEnabled = new CostLimitPatch();
        withEnabled.setEnabled(JsonNodeFactory.instance.booleanNode(true));
        CostLimitPatch withDaily = new CostLimitPatch();
        withDaily.setDailyLimitFen(JsonNodeFactory.instance.textNode("2000"));
        CostLimitPatch withWeekly = new CostLimitPatch();
        withWeekly.setWeeklyLimitFen(JsonNodeFactory.instance.textNode("6000"));
        CostLimitPatch withMonthly = new CostLimitPatch();
        withMonthly.setMonthlyLimitFen(JsonNodeFactory.instance.textNode("30000"));
        for (CostLimitPatch mutatingLimit : List.of(withEnabled, withDaily, withWeekly, withMonthly)) {
            assertEquals(CostBudgetErrorCodeEnum.NOT_READY.code(),
                    assertThrows(ClientException.class,
                            () -> realSvc.updateForOpenApi(42L, 2001L, 3001L, "3", mutatingLimit, warnOff))
                            .getErrorCode());
        }
        when(ledger.ready(any(), any())).thenReturn(true);
    }

    @Test
    void controllersCoverSummaryViewsPatchValidationAndUserAlertSuccess() throws Exception {
        // Non-admin tenant summary & LLM summary responses
        TenantCostStatusRespDTO.Summary tenantSummary = new TenantCostStatusRespDTO.Summary(
                "2001", "SUMMARY", "LIMITED", "2026-12-27T00:00+08:00", "Asia/Shanghai",
                "2026-12-26T12:00+08:00",
                List.of(new ApiKeyCostStatusRespDTO.Hit("TENANT", "DAY", "2026-12-27T00:00+08:00")),
                "已达限额");
        when(tenantBudgetService.statusForOpenApi(42L, 2001L)).thenReturn(tenantSummary);
        mvc.perform(get("/openapi/v1/tenants/2001/cost-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.visibility").value("SUMMARY"))
                .andExpect(jsonPath("$.data.asOf").value("2026-12-26T12:00:00+08:00"))
                .andExpect(jsonPath("$.data.limits[0].periodEnd").value("2026-12-27T00:00:00+08:00"));

        LlmCostStatusRespDTO.Summary llmSummary = new LlmCostStatusRespDTO.Summary(
                "3001", "SUMMARY", "LIMITED", "2026-12-27T00:00+08:00", "Asia/Shanghai",
                "2026-12-26T12:00+08:00",
                List.of(new ApiKeyCostStatusRespDTO.Hit("LLM", "DAY", "2026-12-27T00:00+08:00")),
                "模型限额");
        when(llmBudgetService.status(42L, 2001L, 3001L)).thenReturn(llmSummary);
        mvc.perform(get("/openapi/v1/tenants/2001/llm-services/3001/cost-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.visibility").value("SUMMARY"))
                .andExpect(jsonPath("$.data.asOf").value("2026-12-26T12:00:00+08:00"));

        // PATCH tenant cost-budget happy path with daily, weekly, and null monthly
        when(tenantBudgetService.updateBudgetForOpenApi(eq(42L), eq(2001L), eq("2"), any(), any(), eq(true)))
                .thenReturn(sampleTenantFull("6"));
        mvc.perform(patch("/openapi/v1/tenants/2001/cost-budget")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":\"2\",\"costLimit\":{\"enabled\":true,"
                                + "\"dailyLimitFen\":\"1000\",\"weeklyLimitFen\":\"5000\",\"monthlyLimitFen\":null},"
                                + "\"acknowledgeImmediateLimit\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.observedSettingsVersion").value("6"));

        // PATCH tenant cost-budget invalid DTO shapes -> 400
        for (String invalidJson : List.of(
                "{\"expectedVersion\":\"2\",\"costLimit\":{\"enabled\":\"yes\"}}",
                "{\"expectedVersion\":\"2\",\"costLimit\":{\"dailyLimitFen\":\"abc\"}}",
                "{\"expectedVersion\":\"2\",\"costLimit\":{\"weeklyLimitFen\":\"0\"}}",
                "{\"expectedVersion\":\"2\",\"costLimit\":{\"monthlyLimitFen\":\"999999999999999999999\"}}",
                "{\"expectedVersion\":\"2\",\"costLimit\":null}",
                "{\"expectedVersion\":\"2\",\"costWarning\":null}"
        )) {
            mvc.perform(patch("/openapi/v1/tenants/2001/cost-budget")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(invalidJson))
                    .andExpect(status().isBadRequest());
        }

        // PATCH LLM cost-budget with costLimit (daily/weekly null) + null rejections
        LlmCostStatusRespDTO.Full llmFull = new LlmCostStatusRespDTO.Full(
                "3001", "FULL", new CostLimitConfig(true, "1000", null, null, "2"),
                new LlmCostStatusRespDTO.Warning(false, false, 80, List.of()), true, "CNY", "Asia/Shanghai",
                List.of("API_KEY"), "2026-12-26T12:00+08:00", "READY", "AVAILABLE", null, List.of(), List.of());
        when(llmBudgetService.updateForOpenApi(eq(42L), eq(2001L), eq(3001L), eq("1"), any(), eq(null)))
                .thenReturn(llmFull);
        mvc.perform(patch("/openapi/v1/tenants/2001/llm-services/3001/cost-budget")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":\"1\",\"costLimit\":{\"enabled\":true,"
                                + "\"dailyLimitFen\":\"1000\",\"weeklyLimitFen\":null}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.serviceId").value("3001"));

        mvc.perform(patch("/openapi/v1/tenants/2001/llm-services/3001/cost-budget")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":\"1\",\"costLimit\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(CostBudgetErrorCodeEnum.INVALID_CONFIG.code()));
        mvc.perform(patch("/openapi/v1/tenants/2001/llm-services/3001/cost-budget")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":\"1\",\"costWarning\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(CostBudgetErrorCodeEnum.WARNING_INVALID.code()));

        // PUT /openapi/v1/users/me/cost-alert happy path with periods normalization
        UserCostAlertSettingsRespDTO savedAlert = new UserCostAlertSettingsRespDTO(
                new UserCostAlertSettingsRespDTO.Settings("2",
                        new UserCostAlertSettingsRespDTO.PeriodSettings(true, "1000"),
                        new UserCostAlertSettingsRespDTO.PeriodSettings(false, null),
                        List.of("IN_APP")),
                "CNY", "Asia/Shanghai", "2026-12-26", "2026-12-26T12:00+08:00", "READY",
                "2026-12-26T12:01+08:00", 0L,
                List.of(new UserCostAlertSettingsRespDTO.PeriodUsage(
                        "DAY", "2026-12-26T00:00+08:00", "2026-12-27T00:00+08:00",
                        true, "1000", "200", "0", true, "OK", "2026-12-26T10:00+08:00")),
                List.of());
        when(userAlertSettingsService.replace(eq(42L), any())).thenReturn(savedAlert);
        mvc.perform(put("/openapi/v1/users/me/cost-alert")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":\"1\",\"daily\":{\"enabled\":true,\"thresholdFen\":\"1000\"},"
                                + "\"weekly\":{\"enabled\":false,\"thresholdFen\":null},\"channels\":[\"IN_APP\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.periods[0].periodStart").value("2026-12-26T00:00:00+08:00"))
                .andExpect(jsonPath("$.data.periods[0].triggeredAt").value("2026-12-26T10:00:00+08:00"));
    }

    private TenantCostStatusRespDTO.Full sampleTenantFull(String settingsVersion) {
        return sampleTenantFullWithState(settingsVersion, "AVAILABLE");
    }

    private TenantCostStatusRespDTO.Full sampleTenantFullWithState(String settingsVersion, String budgetState) {
        return new TenantCostStatusRespDTO.Full(
                "2001", "FULL", settingsVersion,
                new CostLimitConfig(true, null, null, "10000", "3"),
                new LlmCostStatusRespDTO.Warning(false, false, 80, List.of()),
                "CNY", "Asia/Shanghai", List.of("API_KEY", "PLAYGROUND"),
                "2026-12-26T12:00+08:00", "READY", budgetState, null,
                List.of(new ApiKeyCostStatusRespDTO.PeriodStatus(
                        "MONTH", "2026-12-01T00:00+08:00", "2027-01-01T00:00+08:00",
                        "10000", "500", "9500", false, false, "10", "0", "0", "0")),
                List.of(),
                new TenantCostStatusRespDTO.Reconciliation(2L, "300"));
    }
}
