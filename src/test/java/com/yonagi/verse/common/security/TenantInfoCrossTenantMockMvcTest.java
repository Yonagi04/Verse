package com.yonagi.verse.common.security;

import com.yonagi.verse.common.web.GlobalExceptionHandler;
import com.yonagi.verse.modules.tenant.service.TenantCrudService;
import com.yonagi.verse.modules.tenant.service.TenantSettingsService;
import com.yonagi.verse.modules.tenant.web.TenantCrudController;
import com.yonagi.verse.modules.tenant.web.TenantSettingsController;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoRespDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class TenantInfoCrossTenantMockMvcTest {

    @AfterEach
    void clearContext() {
        UserContextHolder.clear();
    }

    @Test
    void infoCanReadJoinedTargetWithoutSwitchingWhileSettingsStayScoped() throws Exception {
        TenantCrudService crudService = mock(TenantCrudService.class);
        TenantSettingsService settingsService = mock(TenantSettingsService.class);
        TenantInfoRespDTO detail = new TenantInfoRespDTO();
        detail.setTenantId(21L);
        detail.setName("目标租户");
        when(crudService.getTenantInfo(10L, 21L)).thenReturn(detail);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                        new TenantCrudController(crudService),
                        new TenantSettingsController(settingsService))
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver())
                .addInterceptors(new TenantContextInterceptor(true))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        UserContextHolder.set(new UserContext().setUserId(10L).setCurrentTenantId(20L));

        mvc.perform(get("/api/v1/tenants/21/info"))
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.name").value("目标租户"));
        mvc.perform(get("/api/v1/tenants/21/settings"))
                .andExpect(jsonPath("$.code").value("B000338"));

        verify(crudService).getTenantInfo(10L, 21L);
        verify(settingsService, never()).getSettings(any(), any());
    }
}
