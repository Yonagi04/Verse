package com.yonagi.verse.modules.tenant.service;


import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import com.yonagi.verse.modules.tenant.api.TenantSettingsUpdateReqDTO;
import com.yonagi.verse.modules.tenant.api.TenantSettingsRespDTO;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TenantSettingsServiceTest {

    @org.junit.jupiter.api.BeforeEach void beginSynchronization() {
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
    }
    @org.junit.jupiter.api.AfterEach void clearSynchronization() {
        org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
    }
    @BeforeAll
    static void initTableInfo() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "tenant-settings"), TenantDO.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "tenant-settings-membership"), UserTenantDO.class);
    }

    @Test
    void memberCanReadButCannotUpdateSettings() {
        Fixture fixture = fixture("MEMBER", teamTenant());

        TenantSettingsRespDTO response = fixture.service.getSettings(10L, 20L);
        assertEquals("MEMBER", response.getRole());
        assertFalse(response.getEditable());
        assertFalse(response.getActivityRecordingEnabled());

        assertThrows(ClientException.class,
                () -> fixture.service.updateSettings(10L, 20L, validRequest()));
        verify(fixture.tenantMapper, never()).update(any());
    }

    @Test
    void adminUpdateNormalizesLimitsAndInvalidatesCaches() {
        TenantDO before = teamTenant();
        TenantDO saved = teamTenant();
        saved.setName("Verse 团队");
        saved.setDescription(null);
        saved.setJoinApprovalMode(1);
        saved.setAuditEnabled(1);
        saved.setRateLimitRpm(null);
        saved.setRateLimitTpm(60000);
        Fixture fixture = fixture("ADMIN", before);
        when(fixture.tenantMapper.update(any())).thenReturn(1);
        when(fixture.tenantMapper.selectOne(any())).thenReturn(saved);

        TenantSettingsUpdateReqDTO request = validRequest();
        request.setName("  Verse 团队  ");
        request.setDescription("   ");
        request.setRateLimitRpm(0);
        request.setRateLimitTpm(60000);

        TenantSettingsRespDTO response = fixture.service.updateSettings(10L, 20L, request);

        assertEquals("Verse 团队", response.getName());
        assertNull(response.getDescription());
        assertNull(response.getRateLimitRpm());
        assertEquals(60000, response.getRateLimitTpm());
        assertTrue(response.getEditable());
        org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations().forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
        verify(fixture.redisTemplate).delete("verse:tenant:info:20");
        verify(fixture.rateLimiter).invalidateTenantRpm(20L);
    }

    @Test
    void personalTenantRejectsApprovalMode() {
        Fixture fixture = fixture("SUPER_ADMIN", personalTenant());
        TenantSettingsUpdateReqDTO request = validRequest();
        request.setJoinApprovalMode(1);

        assertThrows(ClientException.class,
                () -> fixture.service.updateSettings(10L, 20L, request));
        verify(fixture.tenantMapper, never()).update(any());
    }

    @Test
    void teamTenantRejectsUnknownApprovalMode() {
        Fixture fixture = fixture("ADMIN", teamTenant());
        TenantSettingsUpdateReqDTO request = validRequest();
        request.setJoinApprovalMode(2);

        assertThrows(ClientException.class,
                () -> fixture.service.updateSettings(10L, 20L, request));
        verify(fixture.tenantMapper, never()).update(any());
    }

    @Test
    void enablingAndDisablingProduceFirstAndLastEvents() {
        TenantDO before = teamTenant();
        TenantDO enabled = teamTenant(); enabled.setActivityRecordingEnabled(1);
        Fixture fixture = fixture("ADMIN", before); TenantActivityRecorder recorder = fixture.activityRecorder;
        when(fixture.tenantMapper.update(any())).thenReturn(1);
        when(fixture.tenantMapper.selectOne(any())).thenReturn(enabled);
        TenantSettingsUpdateReqDTO request = validRequest(); request.setActivityRecordingEnabled(true);
        fixture.service.updateSettings(10L, 20L, request);
        ArgumentCaptor<TenantActivityDraft> captor=ArgumentCaptor.forClass(TenantActivityDraft.class);
        verify(recorder).recordToggle(eq(20L),captor.capture());
        assertEquals(TenantActivityType.ACTIVITY_RECORDING_ENABLED,captor.getValue().type());

        reset(recorder); before.setActivityRecordingEnabled(1); TenantDO disabled=teamTenant(); disabled.setActivityRecordingEnabled(0);
        when(fixture.tenantMapper.selectOne(any())).thenReturn(disabled); request.setActivityRecordingEnabled(false);
        fixture.service.updateSettings(10L,20L,request); verify(recorder).recordToggle(eq(20L),captor.capture());
        assertEquals(TenantActivityType.ACTIVITY_RECORDING_DISABLED,captor.getValue().type());
    }

    @Test
    void unchangedSettingsWhileRecordingStaysClosedProduceNoEvent() {
        TenantDO before = teamTenant();
        Fixture fixture = fixture("ADMIN", before);
        when(fixture.tenantMapper.update(any())).thenReturn(1);
        when(fixture.tenantMapper.selectOne(any())).thenReturn(before, before);
        TenantSettingsUpdateReqDTO request = new TenantSettingsUpdateReqDTO();
        request.setName(before.getName());
        request.setDescription(before.getDescription());
        request.setJoinApprovalMode(before.getJoinApprovalMode());
        request.setAuditEnabled(false);
        request.setActivityRecordingEnabled(false);
        request.setRateLimitRpm(before.getRateLimitRpm());
        request.setRateLimitTpm(before.getRateLimitTpm());

        fixture.service.updateSettings(10L, 20L, request);

        verifyNoInteractions(fixture.activityRecorder);
    }

    @Test
    void freePlanDeltaBlocksNewEnterpriseTogglesAndRateLimitOverCapWhilePreservingLegacy() {
        TenantDO freeTeam = teamTenant();
        freeTeam.setPlanTier("FREE");
        Fixture fixture = fixture("ADMIN", freeTeam);

        // 1. 免费版新增开启加入审批拒绝
        TenantSettingsUpdateReqDTO reqApproval = new TenantSettingsUpdateReqDTO();
        reqApproval.setName("旧名称");
        reqApproval.setJoinApprovalMode(1);
        reqApproval.setAuditEnabled(false);
        reqApproval.setActivityRecordingEnabled(false);
        assertEquals(com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(),
                assertThrows(ClientException.class, () -> fixture.service.updateSettings(10L, 20L, reqApproval)).getErrorCode());

        // 2. 免费版新增开启调用审计拒绝
        TenantSettingsUpdateReqDTO reqAudit = new TenantSettingsUpdateReqDTO();
        reqAudit.setName("旧名称");
        reqAudit.setJoinApprovalMode(0);
        reqAudit.setAuditEnabled(true);
        reqAudit.setActivityRecordingEnabled(false);
        assertEquals(com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(),
                assertThrows(ClientException.class, () -> fixture.service.updateSettings(10L, 20L, reqAudit)).getErrorCode());

        // 3. 免费版新增开启租户动态记录拒绝
        TenantSettingsUpdateReqDTO reqActivity = new TenantSettingsUpdateReqDTO();
        reqActivity.setName("旧名称");
        reqActivity.setJoinApprovalMode(0);
        reqActivity.setAuditEnabled(false);
        reqActivity.setActivityRecordingEnabled(true);
        assertEquals(com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(),
                assertThrows(ClientException.class, () -> fixture.service.updateSettings(10L, 20L, reqActivity)).getErrorCode());

        // 4. 免费版新增超出方案上限的 RPM / TPM 拒绝
        TenantSettingsUpdateReqDTO reqRpm = new TenantSettingsUpdateReqDTO();
        reqRpm.setName("旧名称");
        reqRpm.setJoinApprovalMode(0);
        reqRpm.setAuditEnabled(false);
        reqRpm.setActivityRecordingEnabled(false);
        reqRpm.setRateLimitRpm(500);
        assertEquals(com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP.code(),
                assertThrows(ClientException.class, () -> fixture.service.updateSettings(10L, 20L, reqRpm)).getErrorCode());

        TenantSettingsUpdateReqDTO reqTpm = new TenantSettingsUpdateReqDTO();
        reqTpm.setName("旧名称");
        reqTpm.setJoinApprovalMode(0);
        reqTpm.setAuditEnabled(false);
        reqTpm.setActivityRecordingEnabled(false);
        reqTpm.setRateLimitTpm(500_000);
        assertEquals(com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP.code(),
                assertThrows(ClientException.class, () -> fixture.service.updateSettings(10L, 20L, reqTpm)).getErrorCode());

        // 5. 保留降级前存量高配值只改描述放行
        freeTeam.setJoinApprovalMode(1);
        freeTeam.setAuditEnabled(1);
        freeTeam.setActivityRecordingEnabled(1);
        freeTeam.setRateLimitRpm(500);
        freeTeam.setRateLimitTpm(500_000);
        when(fixture.tenantMapper.update(any())).thenReturn(1);
        TenantSettingsUpdateReqDTO legacyKeep = new TenantSettingsUpdateReqDTO();
        legacyKeep.setName("新名称");
        legacyKeep.setJoinApprovalMode(1);
        legacyKeep.setAuditEnabled(true);
        legacyKeep.setActivityRecordingEnabled(true);
        legacyKeep.setRateLimitRpm(500);
        legacyKeep.setRateLimitTpm(500_000);
        var resp = fixture.service.updateSettings(10L, 20L, legacyKeep);
        assertEquals("FREE", resp.getPlanTier());
        assertFalse(resp.getEffectiveAuditEnabled());
        assertFalse(resp.getEffectiveActivityRecordingEnabled());
    }

    private static Fixture fixture(String role, TenantDO tenant) {
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantMapper userTenantMapper = mock(UserTenantMapper.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator rateLimiter = mock(com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator.class);
        TenantActivityRecorder activityRecorder = mock(TenantActivityRecorder.class);
        UserTenantDO membership = new UserTenantDO();
        membership.setUserId(10L);
        membership.setTenantId(20L);
        membership.setRole(role);
        when(userTenantMapper.selectOne(any())).thenReturn(membership);
        when(userTenantMapper.lockActiveJoiningUser(10L)).thenReturn(10L);
        when(userTenantMapper.selectActiveMembershipForUpdate(10L,20L)).thenReturn(membership);
        when(tenantMapper.selectActiveTenantForUpdate(20L)).thenReturn(tenant);
        when(tenantMapper.selectOne(any())).thenReturn(tenant);
        return new Fixture(tenantMapper, redisTemplate, rateLimiter, activityRecorder,
                new TenantSettingsService(new TenantAccessPolicy(tenantMapper, userTenantMapper),
                tenantMapper,
                userTenantMapper,
                redisTemplate,
                rateLimiter,
                activityRecorder));
    }

    private static TenantDO teamTenant() {
        TenantDO tenant = new TenantDO();
        tenant.setTenantId(20L); tenant.setSettingsVersion(0L);
        tenant.setType("TEAM");
        tenant.setPlanTier("PREMIUM");
        tenant.setName("旧名称");
        tenant.setJoinApprovalMode(0);
        tenant.setAuditEnabled(0);
        tenant.setActivityRecordingEnabled(0);
        return tenant;
    }

    private static TenantDO personalTenant() {
        TenantDO tenant = teamTenant();
        tenant.setType("PERSONAL");
        tenant.setPlanTier("FREE");
        return tenant;
    }

    private static TenantSettingsUpdateReqDTO validRequest() {
        TenantSettingsUpdateReqDTO request = new TenantSettingsUpdateReqDTO();
        request.setName("Verse");
        request.setDescription("统一模型网关");
        request.setJoinApprovalMode(1);
        request.setAuditEnabled(true);
        request.setActivityRecordingEnabled(false);
        request.setRateLimitRpm(1200);
        request.setRateLimitTpm(60000);
        return request;
    }

    private record Fixture(TenantMapper tenantMapper,
                           StringRedisTemplate redisTemplate,
                           com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator rateLimiter,
                           TenantActivityRecorder activityRecorder,
                           TenantSettingsService service) {
    }
}
