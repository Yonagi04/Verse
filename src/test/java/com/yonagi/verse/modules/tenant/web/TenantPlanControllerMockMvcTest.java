package com.yonagi.verse.modules.tenant.web;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.TenantContextInterceptor;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.GlobalExceptionHandler;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.service.TenantPlanQueryService;
import com.yonagi.verse.modules.tenant.service.TenantPlanUpgradeService;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanUpgradeReqDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TenantPlanControllerMockMvcTest {

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void getPlanAndUpgradePlanReturnResultEnvelopeAndRespectTenantContext() throws Exception {
        TenantPlanQueryService queryService = mock(TenantPlanQueryService.class);
        TenantPlanUpgradeService upgradeService = mock(TenantPlanUpgradeService.class);
        TenantPlanRespDTO dto = new TenantPlanRespDTO();
        dto.setTenantId("20");
        dto.setPlanTier("STANDARD");
        dto.setPlanVersion("1");
        dto.setCanUpgrade(true);
        when(queryService.getTenantPlan(10L, 20L)).thenReturn(dto);
        when(upgradeService.upgradePlan(eq(10L), eq(20L), any(TenantPlanUpgradeReqDTO.class))).thenReturn(dto);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new TenantPlanController(queryService, upgradeService))
                .addInterceptors(new TenantContextInterceptor(true))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        UserContextHolder.set(new UserContext().setUserId(10L).setCurrentTenantId(20L));
        mvc.perform(get("/api/v1/tenants/20/plan"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.planTier").value("STANDARD"));

        mvc.perform(post("/api/v1/tenants/20/plan/upgrade")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetPlan\":\"STANDARD\",\"billingCycle\":\"YEARLY\",\"expectedPlanVersion\":\"0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.planVersion").value("1"));

        // 跨租户拦截
        UserContextHolder.set(new UserContext().setUserId(10L).setCurrentTenantId(21L));
        mvc.perform(get("/api/v1/tenants/20/plan"))
                .andExpect(jsonPath("$.code").value("B000338"));
    }

    @Test
    void invalidTargetPlanFailsValidationAndDomainErrorMapsCode() throws Exception {
        TenantPlanQueryService queryService = mock(TenantPlanQueryService.class);
        TenantPlanUpgradeService upgradeService = mock(TenantPlanUpgradeService.class);
        when(upgradeService.upgradePlan(eq(10L), eq(20L), any()))
                .thenThrow(new ClientException(TenantPlanErrorCodeEnum.PLAN_PERSONAL_UPGRADE_FORBIDDEN));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new TenantPlanController(queryService, upgradeService))
                .addInterceptors(new TenantContextInterceptor(true))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        UserContextHolder.set(new UserContext().setUserId(10L).setCurrentTenantId(20L));
        mvc.perform(post("/api/v1/tenants/20/plan/upgrade")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetPlan\":\"FREE\",\"expectedPlanVersion\":\"0\"}"))
                .andExpect(jsonPath("$.code").value("A000001"));
        verifyNoInteractions(upgradeService);

        mvc.perform(post("/api/v1/tenants/20/plan/upgrade")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetPlan\":\"STANDARD\",\"expectedPlanVersion\":\"0\"}"))
                .andExpect(jsonPath("$.code").value("A001800"));
    }
}
