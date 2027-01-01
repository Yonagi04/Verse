package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.modules.tenant.api.TenantQuotaResource;
import com.yonagi.verse.modules.tenant.api.TenantQuotaUsageContributor;
import com.yonagi.verse.modules.tenant.infra.config.TenantPlanProperties;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanRespDTO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TenantPlanQueryServiceTest {

    @Test
    void detectsSoftLockedItemsAndReturnsThreeTierCatalog() {
        TenantAccessPolicy access = mock(TenantAccessPolicy.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        TenantPlanProperties properties = new TenantPlanProperties();
        properties.setDirectUpgradeEnabled(true);

        TenantDO downgradedFree = new TenantDO();
        downgradedFree.setTenantId(100L);
        downgradedFree.setName("Team A");
        downgradedFree.setType("TEAM");
        downgradedFree.setPlanTier("FREE");
        downgradedFree.setPlanVersion(3L);

        UserTenantDO membership = new UserTenantDO();
        membership.setRole("SUPER_ADMIN");
        when(access.membership(1L, 100L)).thenReturn(membership);
        when(access.activeTenant(100L)).thenReturn(downgradedFree);
        when(userTenantService.countActiveMembers(100L)).thenReturn(8L);
        when(userTenantService.countActiveAdmins(100L)).thenReturn(2L);

        List<TenantQuotaUsageContributor> contributors = List.of(
                contributor(TenantQuotaResource.LLM_SERVICE, 9L),
                contributor(TenantQuotaResource.API_KEY, 4L),
                contributor(TenantQuotaResource.PLAYGROUND_PRESET, 5L),
                contributor(TenantQuotaResource.ROUTE_GROUP, 2L)
        );
        TenantPlanQueryService service = new TenantPlanQueryService(access, userTenantService, contributors, properties);

        TenantPlanRespDTO resp = service.getTenantPlan(1L, 100L);

        assertEquals("FREE", resp.getPlanTier());
        assertTrue(resp.getCanUpgrade());
        assertNull(resp.getUpgradeDisabledReason());
        assertEquals(3, resp.getCatalog().size());
        assertEquals(0, resp.getCatalog().get(0).getEntitlement().getMaxCustomRouteGroups());
        assertEquals(5, resp.getCatalog().get(1).getEntitlement().getMaxCustomRouteGroups());
        assertEquals(20, resp.getCatalog().get(2).getEntitlement().getMaxCustomRouteGroups());
        assertEquals(2L, resp.getUsage().getCustomRouteGroupCount());
        assertEquals(5, resp.getSoftLockedItems().size());
        assertTrue(resp.getSoftLockedItems().stream().anyMatch(i -> "MEMBERS".equals(i.getResource()) && i.getUsed() == 8L));
        assertTrue(resp.getSoftLockedItems().stream().anyMatch(i -> "ADMINS".equals(i.getResource()) && i.getUsed() == 2L));
        assertTrue(resp.getSoftLockedItems().stream().anyMatch(i -> "LLM_SERVICES".equals(i.getResource()) && i.getUsed() == 9L));
        assertTrue(resp.getSoftLockedItems().stream().anyMatch(i -> "PLAYGROUND_PRESETS".equals(i.getResource()) && i.getUsed() == 5L));
        assertTrue(resp.getSoftLockedItems().stream().anyMatch(i -> "ROUTE_GROUPS".equals(i.getResource()) && i.getUsed() == 2L && i.getLimit() == 0L));
    }

    @Test
    void reportsExactDisabledReasonsForPersonalMemberAndDirectUpgradeOff() {
        TenantAccessPolicy access = mock(TenantAccessPolicy.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        TenantPlanProperties properties = new TenantPlanProperties();
        properties.setDirectUpgradeEnabled(false);
        TenantPlanQueryService service = new TenantPlanQueryService(access, userTenantService, List.of(), properties);

        TenantDO personal = new TenantDO();
        personal.setTenantId(1L);
        personal.setType("PERSONAL");
        personal.setPlanTier("FREE");
        assertEquals("PERSONAL_TENANT", service.assemble(personal, "SUPER_ADMIN", 1L).getUpgradeDisabledReason());

        TenantDO team = new TenantDO();
        team.setTenantId(2L);
        team.setType("TEAM");
        team.setPlanTier("FREE");
        assertEquals("ROLE_NOT_ADMIN", service.assemble(team, "MEMBER", 1L).getUpgradeDisabledReason());
        assertEquals("DIRECT_UPGRADE_DISABLED", service.assemble(team, "ADMIN", 1L).getUpgradeDisabledReason());

        team.setPlanTier("PREMIUM");
        assertEquals("ALREADY_HIGHEST", service.assemble(team, "SUPER_ADMIN", 1L).getUpgradeDisabledReason());
    }

    @Test
    void exposesPaymentCheckoutAndRenewCapabilitiesWhenCheckoutPortEnabled() {
        TenantAccessPolicy access = mock(TenantAccessPolicy.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        TenantPlanProperties properties = new TenantPlanProperties();
        properties.setDirectUpgradeEnabled(false);

        TenantPlanQueryService service = new TenantPlanQueryService(
                access, userTenantService, List.of(), properties, List.of(() -> true));

        TenantDO team = new TenantDO();
        team.setTenantId(20L);
        team.setName("Pro Team");
        team.setType("TEAM");
        team.setPlanTier("FREE");
        team.setPlanVersion(0L);
        TenantPlanRespDTO freeResp = service.assemble(team, "ADMIN", 1L);
        assertTrue(freeResp.getCanUpgrade());
        assertFalse(freeResp.getCanRenew());
        assertTrue(freeResp.getPaymentCheckoutEnabled());
        assertFalse(freeResp.getDirectUpgradeEnabled());
        assertNull(freeResp.getUpgradeDisabledReason());

        team.setPlanTier("PREMIUM");
        team.setPlanExpireAt(java.time.LocalDateTime.of(2027, 12, 19, 10, 0));
        TenantPlanRespDTO premiumResp = service.assemble(team, "SUPER_ADMIN", 1L);
        assertFalse(premiumResp.getCanUpgrade());
        assertTrue(premiumResp.getCanRenew());
        assertEquals("2027-12-19T10:00", premiumResp.getPlanExpireAt());
    }

    private TenantQuotaUsageContributor contributor(TenantQuotaResource resource, long count) {
        return new TenantQuotaUsageContributor() {
            @Override
            public TenantQuotaResource resource() {
                return resource;
            }

            @Override
            public long countUsage(Long tenantId, Long userId) {
                return count;
            }
        };
    }
}
