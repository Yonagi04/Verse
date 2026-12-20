package com.yonagi.verse.modules.billing.web;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.GlobalExceptionHandler;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionService;
import com.yonagi.verse.modules.billing.web.dto.BillingPortalSessionRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCurrentRespDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BillingSubscriptionControllerTest {

    private BillingSubscriptionService subscriptionService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        subscriptionService = mock(BillingSubscriptionService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new BillingSubscriptionController(subscriptionService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        UserContextHolder.set(new UserContext().setUserId(10L).setCurrentTenantId(100L).setRole("SUPER_ADMIN"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void subscriptionEndpointsValidateInputAndReturnResultEnvelope() throws Exception {
        BillingSubscriptionCurrentRespDTO current = new BillingSubscriptionCurrentRespDTO();
        current.setHasSubscription(true);
        current.setSubscriptionNo("SUB_TEST_1");
        current.setStatus("ACTIVE");
        current.setCanOpenPortal(true);
        when(subscriptionService.getCurrentSubscription(any())).thenReturn(current);

        mockMvc.perform(get("/api/v1/billing/subscriptions/current"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.subscriptionNo").value("SUB_TEST_1"))
                .andExpect(jsonPath("$.data.canOpenPortal").value(true));

        // 缺少 subscriptionNo 被 Bean Validation 拦截
        mockMvc.perform(post("/api/v1/billing/subscriptions/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A000001"));

        BillingSubscriptionCurrentRespDTO canceled = new BillingSubscriptionCurrentRespDTO();
        canceled.setHasSubscription(true);
        canceled.setSubscriptionNo("SUB_TEST_1");
        canceled.setStatus("CANCELED_AT_PERIOD_END");
        when(subscriptionService.cancelSubscription(any(), any())).thenReturn(canceled);
        mockMvc.perform(post("/api/v1/billing/subscriptions/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subscriptionNo\":\"SUB_TEST_1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.status").value("CANCELED_AT_PERIOD_END"));

        BillingPortalSessionRespDTO portal = new BillingPortalSessionRespDTO();
        portal.setPortalUrl("https://billing.stripe.com/session/1");
        when(subscriptionService.createPortalSession(any())).thenReturn(portal);
        mockMvc.perform(post("/api/v1/billing/subscriptions/portal-session"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.portalUrl").value("https://billing.stripe.com/session/1"));

        when(subscriptionService.createPortalSession(any()))
                .thenThrow(new ClientException(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED));
        mockMvc.perform(post("/api/v1/billing/subscriptions/portal-session"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED.code()));
    }
}
