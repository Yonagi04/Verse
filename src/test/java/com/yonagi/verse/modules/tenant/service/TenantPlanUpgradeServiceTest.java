package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator;
import com.yonagi.verse.modules.tenant.infra.config.TenantPlanProperties;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanUpgradeReqDTO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TenantPlanUpgradeServiceTest {

    private TenantMapper tenantMapper;
    private UserTenantMapper userTenantMapper;
    private TenantPlanProperties planProperties;
    private TenantActivityRecorder activityRecorder;
    private TenantPlanQueryService planQueryService;
    private TenantRateLimitInvalidator rateLimitInvalidator;
    private StringRedisTemplate redisTemplate;
    private TenantPlanUpgradeService service;

    @BeforeEach
    void setUp() {
        tenantMapper = mock(TenantMapper.class);
        userTenantMapper = mock(UserTenantMapper.class);
        planProperties = new TenantPlanProperties();
        planProperties.setDirectUpgradeEnabled(true);
        activityRecorder = mock(TenantActivityRecorder.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        when(userTenantService.countActiveMembers(anyLong())).thenReturn(2L);
        when(userTenantService.countActiveAdmins(anyLong())).thenReturn(0L);
        planQueryService = new TenantPlanQueryService(
                mock(TenantAccessPolicy.class), userTenantService, List.of(), planProperties);
        rateLimitInvalidator = mock(TenantRateLimitInvalidator.class);
        redisTemplate = mock(StringRedisTemplate.class);
        service = new TenantPlanUpgradeService(
                tenantMapper, userTenantMapper,
                new DirectTenantPlanUpgradeAuthorizer(planProperties),
                activityRecorder, planQueryService, rateLimitInvalidator,
                redisTemplate, new SimpleMeterRegistry());
    }

    @Test
    void teamAdminCanUpgradeFromFreeToStandard() {
        TenantDO tenant = teamTenant(10L, "FREE", 0L);
        when(tenantMapper.selectActiveTenantForUpdate(10L)).thenReturn(tenant);
        when(userTenantMapper.lockActiveJoiningUser(1L)).thenReturn(1L);
        when(userTenantMapper.selectActiveMembershipForUpdate(1L, 10L)).thenReturn(membership("SUPER_ADMIN"));
        when(tenantMapper.upgradePlan(eq(10L), eq(0L), eq(1L), eq("STANDARD"), any())).thenReturn(1);

        TenantPlanUpgradeReqDTO req = upgradeReq("STANDARD", "YEARLY", "0");
        TenantPlanRespDTO resp = service.upgradePlan(1L, 10L, req);

        assertEquals("STANDARD", resp.getPlanTier());
        assertEquals("1", resp.getPlanVersion());
        assertTrue(resp.getCanUpgrade());
        verify(activityRecorder).recordToggle(eq(10L), any(TenantActivityDraft.class));
        verify(rateLimitInvalidator).invalidateTenantRpm(10L);
    }

    @Test
    void personalTenantUpgradeIsForbidden() {
        TenantDO personal = new TenantDO();
        personal.setTenantId(10L);
        personal.setType("PERSONAL");
        personal.setPlanTier("FREE");
        personal.setPlanVersion(0L);
        when(tenantMapper.selectActiveTenantForUpdate(10L)).thenReturn(personal);
        when(userTenantMapper.lockActiveJoiningUser(1L)).thenReturn(1L);
        when(userTenantMapper.selectActiveMembershipForUpdate(1L, 10L)).thenReturn(membership("SUPER_ADMIN"));

        ClientException ex = assertThrows(ClientException.class,
                () -> service.upgradePlan(1L, 10L, upgradeReq("STANDARD", "MONTHLY", "0")));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_PERSONAL_UPGRADE_FORBIDDEN.code(), ex.getErrorCode());
        verify(tenantMapper, never()).upgradePlan(any(), any(), any(), any(), any());
    }

    @Test
    void memberCannotUpgradeTeamPlan() {
        when(tenantMapper.selectActiveTenantForUpdate(10L)).thenReturn(teamTenant(10L, "FREE", 0L));
        when(userTenantMapper.lockActiveJoiningUser(2L)).thenReturn(2L);
        when(userTenantMapper.selectActiveMembershipForUpdate(2L, 10L)).thenReturn(membership("MEMBER"));

        ClientException ex = assertThrows(ClientException.class,
                () -> service.upgradePlan(2L, 10L, upgradeReq("STANDARD", "MONTHLY", "0")));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), ex.getErrorCode());
    }

    @Test
    void staleVersionOrNonUpwardTransitionOrDisabledDirectUpgradeIsRejected() {
        when(tenantMapper.selectActiveTenantForUpdate(10L)).thenReturn(teamTenant(10L, "STANDARD", 2L));
        when(userTenantMapper.lockActiveJoiningUser(1L)).thenReturn(1L);
        when(userTenantMapper.selectActiveMembershipForUpdate(1L, 10L)).thenReturn(membership("ADMIN"));

        ClientException conflict = assertThrows(ClientException.class,
                () -> service.upgradePlan(1L, 10L, upgradeReq("PREMIUM", "MONTHLY", "1")));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_VERSION_CONFLICT.code(), conflict.getErrorCode());

        ClientException sameTier = assertThrows(ClientException.class,
                () -> service.upgradePlan(1L, 10L, upgradeReq("STANDARD", "MONTHLY", "2")));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_TRANSITION_INVALID.code(), sameTier.getErrorCode());

        planProperties.setDirectUpgradeEnabled(false);
        ClientException disabled = assertThrows(ClientException.class,
                () -> service.upgradePlan(1L, 10L, upgradeReq("PREMIUM", "MONTHLY", "2")));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_DIRECT_UPGRADE_DISABLED.code(), disabled.getErrorCode());
    }

    @Test
    void rejectsInvalidTargetMissingEntitiesCasFailureAndInvalidatesCachesAfterCommitSafely() {
        // 1. 目标方案非法或 FREE 直接拒绝
        ClientException nullTarget = assertThrows(ClientException.class,
                () -> service.upgradePlan(1L, 10L, upgradeReq(null, "MONTHLY", "0")));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_TRANSITION_INVALID.code(), nullTarget.getErrorCode());
        ClientException freeTarget = assertThrows(ClientException.class,
                () -> service.upgradePlan(1L, 10L, upgradeReq("FREE", " ", "0")));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_TRANSITION_INVALID.code(), freeTarget.getErrorCode());

        // 2. 租户 / 活跃用户 / 成员关系缺失
        when(tenantMapper.selectActiveTenantForUpdate(10L)).thenReturn(null);
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_EXIST.code(),
                assertThrows(ClientException.class,
                        () -> service.upgradePlan(1L, 10L, upgradeReq("STANDARD", null, "0"))).getErrorCode());

        TenantDO tenant = teamTenant(10L, "FREE", 0L);
        tenant.setPlanVersion(null);
        when(tenantMapper.selectActiveTenantForUpdate(10L)).thenReturn(tenant);
        when(userTenantMapper.lockActiveJoiningUser(1L)).thenReturn(null);
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class,
                        () -> service.upgradePlan(1L, 10L, upgradeReq("STANDARD", "", "0"))).getErrorCode());

        when(userTenantMapper.lockActiveJoiningUser(1L)).thenReturn(1L);
        when(userTenantMapper.selectActiveMembershipForUpdate(1L, 10L)).thenReturn(null);
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class,
                        () -> service.upgradePlan(1L, 10L, upgradeReq("STANDARD", "", "0"))).getErrorCode());

        // 3. CAS 更新返回 0 抛 ServerException
        when(userTenantMapper.selectActiveMembershipForUpdate(1L, 10L)).thenReturn(membership("SUPER_ADMIN"));
        when(tenantMapper.upgradePlan(eq(10L), eq(0L), eq(1L), eq("STANDARD"), any())).thenReturn(0);
        assertEquals(TenantErrorCodeEnum.TENANT_UPDATE_ERROR.code(),
                assertThrows(com.yonagi.verse.common.convention.exception.ServerException.class,
                        () -> service.upgradePlan(1L, 10L, upgradeReq("STANDARD", " ", "0"))).getErrorCode());

        // 4. 活跃事务中注册 afterCommit 回调，缓存和限流失效异常均被安全兜底吞并
        when(tenantMapper.upgradePlan(eq(10L), eq(0L), eq(1L), eq("STANDARD"), any())).thenReturn(1);
        doThrow(new RuntimeException("redis down")).when(redisTemplate).delete(anyString());
        doThrow(new RuntimeException("rl down")).when(rateLimitInvalidator).invalidateTenantRpm(10L);
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            TenantPlanRespDTO resp = service.upgradePlan(1L, 10L, upgradeReq("STANDARD", null, "0"));
            assertEquals("STANDARD", resp.getPlanTier());
            assertEquals("1", resp.getPlanVersion());
            for (var sync : org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            verify(redisTemplate).delete(anyString());
            verify(rateLimitInvalidator).invalidateTenantRpm(10L);
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    private TenantDO teamTenant(Long id, String tier, long version) {
        TenantDO t = new TenantDO();
        t.setTenantId(id);
        t.setName("Aurora");
        t.setType("TEAM");
        t.setPlanTier(tier);
        t.setPlanVersion(version);
        t.setStatus(1);
        return t;
    }

    private UserTenantDO membership(String role) {
        UserTenantDO m = new UserTenantDO();
        m.setRole(role);
        return m;
    }

    private TenantPlanUpgradeReqDTO upgradeReq(String target, String cycle, String version) {
        TenantPlanUpgradeReqDTO req = new TenantPlanUpgradeReqDTO();
        req.setTargetPlan(target);
        req.setBillingCycle(cycle);
        req.setExpectedPlanVersion(version);
        return req;
    }
}
