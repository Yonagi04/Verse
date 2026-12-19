package com.yonagi.verse.modules.billing.web;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.GlobalExceptionHandler;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAck;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.service.BillingOrderService;
import com.yonagi.verse.modules.billing.service.BillingSyncService;
import com.yonagi.verse.modules.billing.service.BillingWebhookService;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderPageRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingProvidersRespDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BillingControllersMockMvcTest {

    private BillingOrderService orderService;
    private BillingSyncService syncService;
    private BillingWebhookService webhookService;
    private MockMvc orderMvc;
    private MockMvc webhookMvc;

    @BeforeEach
    void setUp() {
        orderService = mock(BillingOrderService.class);
        syncService = mock(BillingSyncService.class);
        webhookService = mock(BillingWebhookService.class);

        BillingProperties props = new BillingProperties();
        props.setWebhookMaxBodyBytes(1024);

        orderMvc = MockMvcBuilders.standaloneSetup(new BillingOrderController(orderService, syncService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        // 同时注册 BillingWebhookExceptionAdvice 与 GlobalExceptionHandler 验证最高优先级隔离生效。
        webhookMvc = MockMvcBuilders.standaloneSetup(new BillingWebhookController(webhookService, props))
                .setControllerAdvice(new BillingWebhookExceptionAdvice(), new GlobalExceptionHandler())
                .build();

        UserContextHolder.set(new UserContext().setUserId(1L).setCurrentTenantId(100L).setRole("SUPER_ADMIN"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void orderControllerValidatesInputAndReturnsResultEnvelope() throws Exception {
        BillingProvidersRespDTO providers = new BillingProvidersRespDTO();
        providers.setEnabled(true);
        providers.setProviders(List.of());
        providers.setPricingCatalog(List.of());
        when(orderService.listProviders()).thenReturn(providers);

        orderMvc.perform(get("/api/v1/billing/providers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.enabled").value(true));

        // 非法枚举值被 Bean Validation 拦截
        orderMvc.perform(post("/api/v1/billing/orders/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderType\":\"INVALID\",\"targetPlan\":\"STANDARD\","
                                + "\"billingCycle\":\"MONTHLY\",\"provider\":\"ALIPAY\","
                                + "\"expectedPlanVersion\":\"0\",\"clientRequestId\":\"req-12345678\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A000001"));

        BillingOrderDetailRespDTO detail = new BillingOrderDetailRespDTO();
        detail.setOrderNo("BO_TEST_1");
        detail.setStatus("PENDING");
        when(orderService.createOrder(any(), any())).thenReturn(detail);
        orderMvc.perform(post("/api/v1/billing/orders/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderType\":\"UPGRADE\",\"targetPlan\":\"STANDARD\","
                                + "\"billingCycle\":\"MONTHLY\",\"provider\":\"ALIPAY\","
                                + "\"expectedPlanVersion\":\"0\",\"clientRequestId\":\"req-12345678\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.orderNo").value("BO_TEST_1"));

        BillingOrderPageRespDTO pageResp = new BillingOrderPageRespDTO();
        pageResp.setPage(1);
        pageResp.setSize(10);
        pageResp.setTotal(1L);
        pageResp.setItems(List.of(detail));
        when(orderService.listOrders(any(), eq(1), eq(10))).thenReturn(pageResp);
        orderMvc.perform(get("/api/v1/billing/orders/list").param("page", "1").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.total").value(1));

        when(orderService.getOrderDetail(any(), eq("BO_TEST_1"))).thenReturn(detail);
        orderMvc.perform(get("/api/v1/billing/orders/BO_TEST_1/info"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.status").value("PENDING"));

        when(syncService.syncOrder(any(), eq("BO_TEST_1"))).thenReturn(detail);
        orderMvc.perform(post("/api/v1/billing/orders/BO_TEST_1/sync"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.orderNo").value("BO_TEST_1"));

        BillingOrderDetailRespDTO canceled = new BillingOrderDetailRespDTO();
        canceled.setOrderNo("BO_TEST_1");
        canceled.setStatus("CANCELED");
        when(syncService.cancelOrder(any(), eq("BO_TEST_1"))).thenReturn(canceled);
        orderMvc.perform(post("/api/v1/billing/orders/BO_TEST_1/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.status").value("CANCELED"));
    }

    @Test
    void webhookControllerReturnsExactProtocolHttpStatusAndIsolatesFromGlobalHandler() throws Exception {
        // 1. 超过 1024 字节硬上限 -> HTTP 413 且绝不进入 Service（支付宝返纯文本，其他渠道返 JSON）
        String oversized = "a".repeat(1200);
        webhookMvc.perform(post("/api/v1/billing/webhooks/alipay")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .content(oversized))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(content().string("failure"));
        webhookMvc.perform(post("/api/v1/billing/webhooks/stripe")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversized))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.reason").value("PAYLOAD_TOO_LARGE"));
        verify(webhookService, never()).handleWebhook(any());

        // 2. HTTP 方法不支持时返回 405 而非被全局异常处理器吞为 200
        webhookMvc.perform(get("/api/v1/billing/webhooks/stripe"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.reason").value("METHOD_NOT_ALLOWED"));
        webhookMvc.perform(put("/api/v1/billing/webhooks/alipay"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().string("failure"));

        // 3. Service 抛未捕获 RuntimeException -> HTTP 500（绝不被 GlobalExceptionHandler 吞为 HTTP 200）
        when(webhookService.handleWebhook(any())).thenThrow(new IllegalStateException("db down"));
        webhookMvc.perform(post("/api/v1/billing/webhooks/stripe")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"evt_1\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.received").value(false));

        // 4. 正常处理返回渠道约定应答
        doReturn(new GatewayWebhookAck(200, "text/plain;charset=UTF-8", "success"))
                .when(webhookService).handleWebhook(any());
        webhookMvc.perform(post("/api/v1/billing/webhooks/alipay")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .content("notify_id=n1&sign=abc"))
                .andExpect(status().isOk())
                .andExpect(content().string("success"));
    }

    @Test
    void webhookExceptionAdviceSanitizesLineBreaksInServletPathLogs() {
        Logger logger = (Logger) LoggerFactory.getLogger(BillingWebhookExceptionAdvice.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            BillingWebhookExceptionAdvice advice = new BillingWebhookExceptionAdvice();
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/billing/webhooks/stripe");
            request.setServletPath("/api/v1/billing/webhooks/stripe\r\nforged");

            ResponseEntity<String> tooLarge = advice.payloadTooLarge(
                    request, new BoundedRequestBodyReader.PayloadTooLargeException(1024));
            assertEquals(413, tooLarge.getStatusCode().value());

            ResponseEntity<String> failure = advice.internalFailure(
                    request, new IllegalStateException("io failure"));
            assertEquals(500, failure.getStatusCode().value());

            assertEquals(2, appender.list.size());
            assertTrue(appender.list.get(0).getFormattedMessage()
                    .contains("path=/api/v1/billing/webhooks/stripe__forged"));
            assertTrue(appender.list.get(1).getFormattedMessage()
                    .contains("path=/api/v1/billing/webhooks/stripe__forged"));
            for (ILoggingEvent event : appender.list) {
                assertFalse(event.getFormattedMessage().contains("\r"));
                assertFalse(event.getFormattedMessage().contains("\n"));
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
