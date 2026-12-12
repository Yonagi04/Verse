package com.yonagi.verse.modules.budget.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.messaging.MessagingProperties;
import com.yonagi.verse.common.util.BudgetPeriodResolver;
import com.yonagi.verse.modules.budget.web.dto.CostNotificationReadinessRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link CostNotificationReadinessService} 的权限校验、渠道就绪度判断与管理员联系方式缺口汇总。
 */
class CostNotificationReadinessServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-12T10:30:00Z");

    private final TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
    private final TenantMembershipPort tenantMembership = mock(TenantMembershipPort.class);
    private final MessagingProperties properties = new MessagingProperties();
    private final BudgetPeriodResolver periodResolver =
            new BudgetPeriodResolver(Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

    private CostNotificationReadinessService service;

    @BeforeEach
    void setUp() {
        service = new CostNotificationReadinessService(
                tenantAccess, tenantMembership, properties, periodResolver);
    }

    @Test
    void rejectsNonAdminBeforeReadingContacts() {
        doThrow(new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED))
                .when(tenantAccess).requireAdmin(7L, 20L);

        ClientException ex = assertThrows(ClientException.class, () -> service.readiness(7L, 20L));

        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), ex.getErrorCode());
        verifyNoInteractions(tenantMembership);
    }

    @Test
    void reportsConfiguredChannelsContactsAndTimestampForModelReadiness() {
        properties.getSms().setProvider("aliyun");
        properties.getSms().setSignName("Verse");
        properties.getSms().setCostWarningTemplateCode("SMS_WARN");
        properties.getSms().setCostLimitTemplateCode("SMS_LIMIT");
        properties.getEmail().setProvider("aliyun");
        properties.getEmail().setAccountName("noreply@verse.test");
        when(tenantMembership.administratorContacts(20L))
                .thenReturn(new TenantMembershipPort.AdministratorContactsSummary(3, 1L, 2L));

        CostNotificationReadinessRespDTO resp = service.readiness(1L, 20L);

        verify(tenantAccess).requireAdmin(1L, 20L);
        assertEquals(2, resp.channels().size());
        assertEquals(new CostNotificationReadinessRespDTO.Channel("SMS", true, null), resp.channels().get(0));
        assertEquals(new CostNotificationReadinessRespDTO.Channel("EMAIL", true, null), resp.channels().get(1));
        assertEquals(new CostNotificationReadinessRespDTO.Administrators(3, 1L, 2L), resp.administrators());
        assertEquals("2026-12-12T18:30+08:00", resp.asOf());
    }

    @Test
    void reportsDisabledAndMissingConfigurationReasonCodes() {
        properties.getSms().setProvider("disabled");
        properties.getEmail().setProvider("disabled");
        when(tenantMembership.administratorContacts(20L)).thenReturn(null);

        CostNotificationReadinessRespDTO disabledResp = service.readiness(1L, 20L);

        assertEquals(
                new CostNotificationReadinessRespDTO.Channel("SMS", false, "CHANNEL_DISABLED"),
                disabledResp.channels().get(0));
        assertEquals(
                new CostNotificationReadinessRespDTO.Channel("EMAIL", false, "CHANNEL_NOT_CONFIGURED"),
                disabledResp.channels().get(1));
        assertNull(disabledResp.administrators());

        properties.getSms().setProvider("aliyun");
        properties.getSms().setSignName("   ");
        properties.getEmail().setProvider("mailpit");
        properties.getEmail().setAccountName(" ");

        CostNotificationReadinessRespDTO missingTemplateResp = service.readiness(1L, 20L);

        assertEquals(
                new CostNotificationReadinessRespDTO.Channel("SMS", false, "TEMPLATE_MISSING"),
                missingTemplateResp.channels().get(0));
        assertEquals(
                new CostNotificationReadinessRespDTO.Channel("EMAIL", false, "CHANNEL_NOT_CONFIGURED"),
                missingTemplateResp.channels().get(1));
    }

    @Test
    void tenantReadinessChecksTenantSpecificSmsTemplates() {
        properties.getSms().setProvider("aliyun");
        properties.getSms().setSignName("Verse");
        properties.getSms().setCostWarningTemplateCode("MODEL_WARN");
        properties.getSms().setCostLimitTemplateCode("MODEL_LIMIT");
        properties.getSms().setTenantCostWarningTemplateCode(null);
        properties.getSms().setTenantCostLimitTemplateCode("TENANT_LIMIT");
        properties.getEmail().setProvider("mailpit");
        properties.getEmail().setAccountName("alerts@verse.test");

        CostNotificationReadinessRespDTO incomplete = service.tenantReadiness(1L, 20L);

        assertFalse(incomplete.channels().get(0).configured());
        assertEquals("TEMPLATE_MISSING", incomplete.channels().get(0).reasonCode());
        assertTrue(incomplete.channels().get(1).configured());

        properties.getSms().setTenantCostWarningTemplateCode("TENANT_WARN");

        CostNotificationReadinessRespDTO ready = service.tenantReadiness(1L, 20L);

        assertTrue(ready.channels().get(0).configured());
        assertNull(ready.channels().get(0).reasonCode());
    }
}
