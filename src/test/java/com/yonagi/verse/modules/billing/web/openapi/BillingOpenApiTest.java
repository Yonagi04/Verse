package com.yonagi.verse.modules.billing.web.openapi;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.OpenApiExceptionHandler;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import com.yonagi.verse.common.web.OpenApiResponseAdvice;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import com.yonagi.verse.modules.billing.infra.mapper.BillingOrderMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingPromoUsageMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingRefundMapper;
import com.yonagi.verse.modules.billing.infra.mapper.BillingSubscriptionMapper;
import com.yonagi.verse.modules.billing.service.BillingGatewayRegistry;
import com.yonagi.verse.modules.billing.service.BillingOrderService;
import com.yonagi.verse.modules.billing.service.BillingOrderTxService;
import com.yonagi.verse.modules.billing.service.BillingRemoteUnbindExecutor;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionService;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionTxService;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderPageRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingProvidersRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCurrentRespDTO;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanFulfillmentPort;
import com.yonagi.verse.modules.tenant.web.openapi.TenantOpenApiErrorStatusContributor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BillingOpenApiTest {

    private BillingOrderService mockOrderService;
    private BillingSubscriptionService mockSubscriptionService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mockOrderService = mock(BillingOrderService.class);
        mockSubscriptionService = mock(BillingSubscriptionService.class);
        OpenApiHttpStatusMapper statusMapper = new OpenApiHttpStatusMapper(List.of(
                new BillingOpenApiErrorStatusContributor(),
                new TenantOpenApiErrorStatusContributor()));
        mvc = MockMvcBuilders.standaloneSetup(new BillingOpenApiController(mockOrderService, mockSubscriptionService))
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
    void statelessServicesEnforceStrictPaginationPersonalTenant404AndStripCheckoutPayload() {
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingRefundMapper refundMapper = mock(BillingRefundMapper.class);
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);

        BillingOrderService realOrderService = new BillingOrderService(
                new BillingProperties(), mock(BillingGatewayRegistry.class), mock(BillingOrderTxService.class),
                orderMapper, refundMapper, tenantAccess, mock(StringRedisTemplate.class),
                mock(RedissonClient.class), new SimpleMeterRegistry());

        // Java Gate A-07: invalid page/size rejected with 400 (no silent clamping)
        assertEquals(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(),
                assertThrows(ClientException.class,
                        () -> realOrderService.listOrdersForOpenApi(42L, 2001L, 0, 20)).getErrorCode());
        assertEquals(BillingErrorCodeEnum.BILLING_INVALID_REQUEST.code(),
                assertThrows(ClientException.class,
                        () -> realOrderService.listOrdersForOpenApi(42L, 2001L, 1, 51)).getErrorCode());

        // Personal tenant -> 404 BILLING_ORDER_NOT_FOUND
        TenantAccessPort.TenantSnapshot personal = new TenantAccessPort.TenantSnapshot(
                1001L, "Personal", "PERSONAL", 42L, 1, null, null, 0, 1, 0);
        when(tenantAccess.requireMember(42L, 1001L)).thenReturn(personal);
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND.code(),
                assertThrows(ClientException.class,
                        () -> realOrderService.listOrdersForOpenApi(42L, 1001L, 1, 20)).getErrorCode());

        // Team admin order detail -> strips checkoutPayload
        TenantAccessPort.TenantSnapshot team = new TenantAccessPort.TenantSnapshot(
                2001L, "Acme", "TEAM", 42L, 1, null, null, 1, 1, 1);
        when(tenantAccess.requireMember(42L, 2001L)).thenReturn(team);
        BillingOrderDO pendingOrder = new BillingOrderDO();
        pendingOrder.setOrderNo("ORD-20261226-001");
        pendingOrder.setTenantId(2001L);
        pendingOrder.setStatus("PENDING");
        pendingOrder.setCheckoutType("REDIRECT_URL");
        pendingOrder.setCheckoutPayload("https://pay.stripe.com/secret-session");
        pendingOrder.setExpiresAt(LocalDateTime.of(2027, 1, 1, 0, 0));
        pendingOrder.setCreateTime(LocalDateTime.of(2026, 12, 26, 12, 0));
        when(orderMapper.selectByOrderNoAndTenant("ORD-20261226-001", 2001L)).thenReturn(pendingOrder);

        BillingOrderDetailRespDTO detail = realOrderService.getOrderDetailForOpenApi(42L, 2001L, "ORD-20261226-001");
        assertNull(detail.getCheckoutPayload());

        // Subscription personal tenant -> 404 BILLING_SUBSCRIPTION_NOT_FOUND
        BillingSubscriptionService realSubService = new BillingSubscriptionService(
                new BillingProperties(), mock(BillingSubscriptionMapper.class), mock(BillingPromoUsageMapper.class),
                mock(BillingSubscriptionTxService.class), mock(BillingRemoteUnbindExecutor.class),
                mock(BillingGatewayRegistry.class), tenantAccess, mock(TenantPlanFulfillmentPort.class),
                mock(UserDirectoryPort.class), mock(StringRedisTemplate.class));
        assertEquals(BillingErrorCodeEnum.BILLING_SUBSCRIPTION_NOT_FOUND.code(),
                assertThrows(ClientException.class,
                        () -> realSubService.getCurrentSubscriptionForOpenApi(42L, 1001L)).getErrorCode());
    }

    @Test
    void controllersNormalizeTimestampsAndStripSensitiveInteractiveFields() throws Exception {
        BillingProvidersRespDTO providers = new BillingProvidersRespDTO();
        providers.setEnabled(true);
        providers.setProviders(List.of());
        providers.setPricingCatalog(List.of());
        when(mockOrderService.listProviders()).thenReturn(providers);
        mvc.perform(get("/openapi/v1/billing/providers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true));

        BillingOrderDetailRespDTO order = new BillingOrderDetailRespDTO();
        order.setOrderNo("ORD-1");
        order.setTenantId("2001");
        order.setStatus("FULFILLED");
        order.setCheckoutType("REDIRECT_URL");
        order.setCheckoutPayload("https://secret");
        order.setCreateTime("2026-12-26T12:00");
        order.setPaidAt("2026-12-26T12:01:30");

        BillingOrderPageRespDTO page = new BillingOrderPageRespDTO();
        page.setPage(1);
        page.setSize(20);
        page.setTotal(1L);
        page.setItems(List.of(order));
        when(mockOrderService.listOrdersForOpenApi(42L, 2001L, 1, 20)).thenReturn(page);

        mvc.perform(get("/openapi/v1/tenants/2001/billing/orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalPages").value(1))
                .andExpect(jsonPath("$.data.items[0].orderNo").value("ORD-1"))
                .andExpect(jsonPath("$.data.items[0].createdAt").value("2026-12-26T12:00:00+08:00"))
                .andExpect(jsonPath("$.data.items[0].paidAt").value("2026-12-26T12:01:30+08:00"))
                .andExpect(jsonPath("$.data.items[0].checkoutPayload").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].checkoutType").doesNotExist());

        when(mockOrderService.getOrderDetailForOpenApi(42L, 2001L, "ORD-1")).thenReturn(order);
        mvc.perform(get("/openapi/v1/tenants/2001/billing/orders/ORD-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkoutPayload").doesNotExist())
                .andExpect(jsonPath("$.data.createdAt").value("2026-12-26T12:00:00+08:00"));

        BillingSubscriptionCurrentRespDTO sub = new BillingSubscriptionCurrentRespDTO();
        sub.setHasSubscription(true);
        sub.setSubscriptionNo("SUB-1");
        sub.setStatus("ACTIVE");
        sub.setCanCancel(true);
        sub.setCanOpenPortal(true);
        sub.setNextBillingAt("2027-01-26T00:00");
        sub.setFirstMonthDiscountEligibility(Map.of());
        when(mockSubscriptionService.getCurrentSubscriptionForOpenApi(42L, 2001L)).thenReturn(sub);

        mvc.perform(get("/openapi/v1/tenants/2001/billing/subscription"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.subscriptionNo").value("SUB-1"))
                .andExpect(jsonPath("$.data.nextBillingAt").value("2027-01-26T00:00:00+08:00"))
                .andExpect(jsonPath("$.data.canOpenPortal").doesNotExist())
                .andExpect(jsonPath("$.data.canCancel").doesNotExist());

        when(mockOrderService.listOrdersForOpenApi(42L, 9999L, 1, 20))
                .thenThrow(new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED));
        mvc.perform(get("/openapi/v1/tenants/9999/billing/orders"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(TenantErrorCodeEnum.TENANT_NOT_EXIST.code()));

        BillingOrderPageRespDTO emptyPage = new BillingOrderPageRespDTO();
        emptyPage.setPage(1);
        emptyPage.setSize(null);
        emptyPage.setTotal(0L);
        emptyPage.setItems(null);
        when(mockOrderService.listOrdersForOpenApi(42L, 2002L, 1, 20)).thenReturn(emptyPage);
        mvc.perform(get("/openapi/v1/tenants/2002/billing/orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.totalPages").value(0))
                .andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.items").isEmpty());
    }

    @Test
    void listOrdersAndDetailCoverPaginationBoundariesEmptyAndMissingOrders() {
        BillingOrderMapper orderMapper = mock(BillingOrderMapper.class);
        BillingRefundMapper refundMapper = mock(BillingRefundMapper.class);
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);

        BillingOrderService realOrderService = new BillingOrderService(
                new BillingProperties(), mock(BillingGatewayRegistry.class), mock(BillingOrderTxService.class),
                orderMapper, refundMapper, tenantAccess, mock(StringRedisTemplate.class),
                mock(RedissonClient.class), new SimpleMeterRegistry());

        TenantAccessPort.TenantSnapshot team = new TenantAccessPort.TenantSnapshot(
                2001L, "Acme", "TEAM", 42L, 1, null, null, 1, 1, 1);
        when(tenantAccess.requireMember(42L, 2001L)).thenReturn(team);

        // total == 0 -> defaults page=1, size=20, skips page query
        when(orderMapper.countByTenant(2001L)).thenReturn(0L);
        BillingOrderPageRespDTO emptyResp = realOrderService.listOrdersForOpenApi(42L, 2001L, null, null);
        assertEquals(1, emptyResp.getPage());
        assertEquals(20, emptyResp.getSize());
        assertEquals(0L, emptyResp.getTotal());
        assertTrue(emptyResp.getItems().isEmpty());
        verify(orderMapper, never()).selectPageByTenant(anyLong(), anyInt(), anyInt());

        // offset >= total -> returns empty items without page query
        when(orderMapper.countByTenant(2001L)).thenReturn(5L);
        BillingOrderPageRespDTO beyondResp = realOrderService.listOrdersForOpenApi(42L, 2001L, 3, 20);
        assertEquals(5L, beyondResp.getTotal());
        assertTrue(beyondResp.getItems().isEmpty());
        verify(orderMapper, never()).selectPageByTenant(anyLong(), anyInt(), anyInt());

        // Normal page with refund and stripped checkoutPayload
        BillingOrderDO order = new BillingOrderDO();
        order.setOrderNo("ORD-20261226-002");
        order.setTenantId(2001L);
        order.setStatus("REFUNDED");
        order.setProvider("STRIPE");
        order.setCurrency("CNY");
        order.setAmountMinor(9900L);
        order.setCheckoutType("REDIRECT_URL");
        order.setCheckoutPayload("https://pay.stripe.com/secret");
        order.setCreateTime(LocalDateTime.of(2026, 12, 26, 12, 0));

        BillingRefundDO refund = new BillingRefundDO();
        refund.setOrderNo("ORD-20261226-002");
        refund.setRefundNo("REF-001");
        refund.setStatus("SUCCEEDED");
        refund.setRefundAmountMinor(9900L);

        when(orderMapper.countByTenant(2001L)).thenReturn(1L);
        when(orderMapper.selectPageByTenant(2001L, 0, 20)).thenReturn(List.of(order));
        when(refundMapper.selectByOrderNos(List.of("ORD-20261226-002"))).thenReturn(List.of(refund));

        BillingOrderPageRespDTO filledResp = realOrderService.listOrdersForOpenApi(42L, 2001L, 1, 20);
        assertEquals(1L, filledResp.getTotal());
        assertEquals(1, filledResp.getItems().size());
        assertEquals("ORD-20261226-002", filledResp.getItems().get(0).getOrderNo());
        assertNull(filledResp.getItems().get(0).getCheckoutPayload());

        // Blank, null, or missing orderNo -> 404 BILLING_ORDER_NOT_FOUND
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND.code(),
                assertThrows(ClientException.class,
                        () -> realOrderService.getOrderDetailForOpenApi(42L, 2001L, null)).getErrorCode());
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND.code(),
                assertThrows(ClientException.class,
                        () -> realOrderService.getOrderDetailForOpenApi(42L, 2001L, "   ")).getErrorCode());
        when(orderMapper.selectByOrderNoAndTenant("ORD-MISSING", 2001L)).thenReturn(null);
        assertEquals(BillingErrorCodeEnum.BILLING_ORDER_NOT_FOUND.code(),
                assertThrows(ClientException.class,
                        () -> realOrderService.getOrderDetailForOpenApi(42L, 2001L, " ORD-MISSING ")).getErrorCode());
    }

    @Test
    void getCurrentSubscriptionForOpenApiReturnsActiveSubscriptionAndEligibilityForTeamAdmin() {
        BillingSubscriptionMapper subMapper = mock(BillingSubscriptionMapper.class);
        BillingPromoUsageMapper promoMapper = mock(BillingPromoUsageMapper.class);
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
        UserDirectoryPort userDirectory = mock(UserDirectoryPort.class);

        BillingSubscriptionService realSubService = new BillingSubscriptionService(
                new BillingProperties(), subMapper, promoMapper,
                mock(BillingSubscriptionTxService.class), mock(BillingRemoteUnbindExecutor.class),
                mock(BillingGatewayRegistry.class), tenantAccess, mock(TenantPlanFulfillmentPort.class),
                userDirectory, mock(StringRedisTemplate.class));

        TenantAccessPort.TenantSnapshot team = new TenantAccessPort.TenantSnapshot(
                2001L, "Acme", "TEAM", 42L, 1, null, null, 1, 1, 1);
        when(tenantAccess.requireMember(42L, 2001L)).thenReturn(team);

        BillingSubscriptionDO activeSub = new BillingSubscriptionDO();
        activeSub.setSubscriptionNo("SUB-20261226-001");
        activeSub.setTenantId(2001L);
        activeSub.setStatus("ACTIVE");
        activeSub.setProvider("STRIPE");
        activeSub.setCurrency("CNY");
        activeSub.setPlanTier("STANDARD");
        activeSub.setRecurringAmountMinor(9900L);
        activeSub.setFirstMonthDiscounted(1);
        activeSub.setSubscriberUserId(42L);
        activeSub.setProviderCustomerId("cus_123");
        activeSub.setNextBillingAt(LocalDateTime.of(2027, 1, 26, 0, 0));

        when(subMapper.selectActiveByTenant(2001L)).thenReturn(activeSub);
        when(promoMapper.selectUsedTiersByTenantAndPromo(2001L, "AUTO_RENEW_FIRST_MONTH_88"))
                .thenReturn(List.of("STANDARD"));
        when(userDirectory.findActiveUser(42L)).thenReturn(java.util.Optional.of(
                new UserDirectoryPort.UserProfileView(42L, "alice", "Alice", null, 1, 0, null)));

        BillingSubscriptionCurrentRespDTO resp = realSubService.getCurrentSubscriptionForOpenApi(42L, 2001L);
        assertTrue(resp.getHasSubscription());
        assertEquals("SUB-20261226-001", resp.getSubscriptionNo());
        assertEquals("Alice", resp.getSubscriberDisplayName());
        assertFalse(resp.getFirstMonthDiscountEligibility().get("STANDARD").getEligible());
        assertTrue(resp.getFirstMonthDiscountEligibility().get("PREMIUM").getEligible());
    }
}
