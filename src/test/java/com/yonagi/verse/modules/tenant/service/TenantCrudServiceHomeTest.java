package com.yonagi.verse.modules.tenant.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.yonagi.verse.common.security.JwtUtil;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.identity.api.CurrentTenantState;
import com.yonagi.verse.modules.notification.infra.mapper.NotificationMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoListRespDTO;
import com.yonagi.verse.modules.notification.service.NotificationService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;

class TenantCrudServiceHomeTest {

    @BeforeAll
    static void initTableInfo() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "tenant-home"), TenantDO.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "tenant-home-members"), UserTenantDO.class);
    }

    @Test
    void homeResponseContainsResolvedBrandingAndDynamicMembership() {
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        TenantMediaService mediaService = mock(TenantMediaService.class);
        CurrentTenantStateService currentState = mock(CurrentTenantStateService.class);
        TenantCrudService service = new TenantCrudService(com.yonagi.verse.support.AccessTestSupport.tenant(tenantMapper, userTenantService),
                tenantMapper, mock(com.yonagi.verse.modules.budget.service.TenantCostBudgetLedger.class),
                userTenantService,
                mock(com.yonagi.verse.modules.identity.api.UserDirectoryPort.class),
                redisTemplate,
                mock(JwtUtil.class),
                mock(com.yonagi.verse.modules.tenant.api.TenantNotificationPort.class),
                mock(TenantValidationHelper.class),
                mediaService,
                currentState,
                mock(TenantActivityRecorder.class));

        TenantDO tenant = new TenantDO();
        tenant.setTenantId(20L);
        tenant.setName("Verse 团队");
        tenant.setType("TEAM");
        tenant.setDescription("统一模型网关团队");
        tenant.setLogo("tenants/20/logo/logo.webp");
        tenant.setBanner("tenants/20/banner/banner.webp");
        when(redisTemplate.opsForValue().get(anyString())).thenReturn(null);
        when(userTenantService.isUserJoinedTenant(10L, 20L)).thenReturn(true);
        when(userTenantService.getRoleByUserIdAndTenantId(10L, 20L)).thenReturn("ADMIN");
        when(userTenantService.countActiveMembers(20L)).thenReturn(6L);
        when(tenantMapper.selectOne(any())).thenReturn(tenant);
        when(mediaService.resolveUrl(tenant.getLogo())).thenReturn("https://assets.example/verse/" + tenant.getLogo());
        when(mediaService.resolveUrl(tenant.getBanner())).thenReturn("https://assets.example/verse/" + tenant.getBanner());

        TenantInfoRespDTO response = service.getTenantInfo(10L, 20L);

        assertEquals("ADMIN", response.getRole());
        assertEquals(6L, response.getMemberCount());
        assertEquals("https://assets.example/verse/tenants/20/logo/logo.webp", response.getLogoUrl());
        assertEquals("https://assets.example/verse/tenants/20/banner/banner.webp", response.getBannerUrl());
        verify(currentState, never()).switchTenant(any(), any());
    }

    @Test
    void cachedTenantDataIsOverwrittenWithCurrentUsersRole() {
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        TenantCrudService service = new TenantCrudService(com.yonagi.verse.support.AccessTestSupport.tenant(tenantMapper, userTenantService),
                tenantMapper, mock(com.yonagi.verse.modules.budget.service.TenantCostBudgetLedger.class),
                userTenantService,
                mock(com.yonagi.verse.modules.identity.api.UserDirectoryPort.class),
                redisTemplate,
                mock(JwtUtil.class),
                mock(com.yonagi.verse.modules.tenant.api.TenantNotificationPort.class),
                mock(TenantValidationHelper.class),
                mock(TenantMediaService.class),
                mock(CurrentTenantStateService.class),
                mock(TenantActivityRecorder.class));

        when(redisTemplate.opsForValue().get(anyString())).thenReturn(
                "{\"tenantId\":\"20\",\"name\":\"Verse 团队\",\"type\":\"TEAM\",\"role\":\"SUPER_ADMIN\"}");
        TenantDO tenant = new TenantDO();
        tenant.setTenantId(20L);
        when(tenantMapper.selectOne(any())).thenReturn(tenant);
        when(userTenantService.isUserJoinedTenant(11L, 20L)).thenReturn(true);
        when(userTenantService.getRoleByUserIdAndTenantId(11L, 20L)).thenReturn("MEMBER");
        when(userTenantService.countActiveMembers(20L)).thenReturn(3L);

        TenantInfoRespDTO response = service.getTenantInfo(11L, 20L);

        assertEquals("MEMBER", response.getRole());
        assertEquals(3L, response.getMemberCount());
        assertNull(response.getLogoUrl());
    }

    @Test
    void listReturnsPersistedFavoriteAndPinForEachMembership() {
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        CurrentTenantStateService currentState = mock(CurrentTenantStateService.class);
        TenantCrudService service = new TenantCrudService(com.yonagi.verse.support.AccessTestSupport.tenant(tenantMapper, userTenantService),
                tenantMapper, mock(com.yonagi.verse.modules.budget.service.TenantCostBudgetLedger.class),
                userTenantService,
                mock(com.yonagi.verse.modules.identity.api.UserDirectoryPort.class),
                mock(StringRedisTemplate.class),
                mock(JwtUtil.class),
                mock(com.yonagi.verse.modules.tenant.api.TenantNotificationPort.class),
                mock(TenantValidationHelper.class),
                mock(TenantMediaService.class),
                currentState,
                mock(TenantActivityRecorder.class));
        when(currentState.resolveCurrentTenant(10L)).thenReturn(new CurrentTenantState().setTenantId(20L));
        UserTenantDO membership = new UserTenantDO();
        membership.setTenantId(20L);
        membership.setRole("ADMIN");
        membership.setFavorite(true);
        membership.setPinned(true);
        when(userTenantService.getUserTenantList(10L, Boolean.FALSE, 10L)).thenReturn(List.of(membership));
        TenantDO tenant = new TenantDO();
        tenant.setTenantId(20L);
        tenant.setName("Verse 团队");
        when(tenantMapper.selectList(any())).thenReturn(List.of(tenant));

        TenantInfoListRespDTO item = service.listTenants(10L).get(0);

        assertEquals(true, item.isFavorite());
        assertEquals(true, item.isPinned());
    }

    @Test
    void cachedDetailCannotBeReadAfterMembershipRemoval() {
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        CurrentTenantStateService currentState = mock(CurrentTenantStateService.class);
        TenantCrudService service = new TenantCrudService(com.yonagi.verse.support.AccessTestSupport.tenant(tenantMapper, userTenantService),
                tenantMapper, mock(com.yonagi.verse.modules.budget.service.TenantCostBudgetLedger.class),
                userTenantService,
                mock(com.yonagi.verse.modules.identity.api.UserDirectoryPort.class),
                redisTemplate,
                mock(JwtUtil.class),
                mock(com.yonagi.verse.modules.tenant.api.TenantNotificationPort.class),
                mock(TenantValidationHelper.class),
                mock(TenantMediaService.class),
                currentState,
                mock(TenantActivityRecorder.class));
        TenantDO tenant = new TenantDO();
        tenant.setTenantId(20L);
        when(tenantMapper.selectOne(any())).thenReturn(tenant);
        when(redisTemplate.opsForValue().get(anyString())).thenReturn("{\"tenantId\":\"20\"}");

        assertThrows(ClientException.class, () -> service.getTenantInfo(10L, 20L));
        verify(currentState, never()).switchTenant(any(), any());
        verify(redisTemplate.opsForValue(), never()).get(anyString());
    }

    @Test
    void cachedDetailCannotBeReadAfterTenantIsDisabled() {
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        TenantCrudService service = new TenantCrudService(com.yonagi.verse.support.AccessTestSupport.tenant(tenantMapper, userTenantService),
                tenantMapper, mock(com.yonagi.verse.modules.budget.service.TenantCostBudgetLedger.class),
                userTenantService,
                mock(com.yonagi.verse.modules.identity.api.UserDirectoryPort.class),
                redisTemplate,
                mock(JwtUtil.class),
                mock(com.yonagi.verse.modules.tenant.api.TenantNotificationPort.class),
                mock(TenantValidationHelper.class),
                mock(TenantMediaService.class),
                mock(CurrentTenantStateService.class),
                mock(TenantActivityRecorder.class));
        when(redisTemplate.opsForValue().get(anyString())).thenReturn("{\"tenantId\":\"20\"}");

        assertThrows(ClientException.class, () -> service.getTenantInfo(10L, 20L));
        verify(userTenantService, never()).isUserJoinedTenant(any(), any());
        verify(redisTemplate.opsForValue(), never()).get(anyString());
    }

    @Test
    void createTenantAndAnnouncementEnforceFreeTeamCapAndNotificationPlanGate() {
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        var userDirectory = mock(com.yonagi.verse.modules.identity.api.UserDirectoryPort.class);
        var notificationPort = mock(com.yonagi.verse.modules.tenant.api.TenantNotificationPort.class);
        TenantValidationHelper validation = mock(TenantValidationHelper.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        TenantCrudService service = new TenantCrudService(
                com.yonagi.verse.support.AccessTestSupport.tenant(tenantMapper, userTenantService),
                tenantMapper, mock(com.yonagi.verse.modules.budget.service.TenantCostBudgetLedger.class),
                userTenantService, userDirectory, redisTemplate, mock(JwtUtil.class),
                notificationPort, validation, mock(TenantMediaService.class),
                mock(CurrentTenantStateService.class), mock(TenantActivityRecorder.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "maxNotificationSendPerDay", 50);

        // 1. createTenant：账号非活跃拒绝；已拥有 1 个免费团队拒绝；达标创建成功写入 FREE / version=0
        var createReq = new com.yonagi.verse.modules.tenant.web.dto.TenantCreateReqDTO();
        createReq.setName("新团队");
        when(userDirectory.lockActiveUserForUpdate(10L)).thenReturn(java.util.Optional.empty());
        assertThrows(ClientException.class, () -> service.createTenant(10L, createReq));

        when(userDirectory.lockActiveUserForUpdate(10L)).thenReturn(java.util.Optional.of(
                new com.yonagi.verse.modules.identity.api.UserDirectoryPort.UserContactView(
                        10L, "alice", "Alice", null, null, null, null, 1, 0, null)));
        when(userTenantService.getUserJoinedTenantCount(10L)).thenReturn(2L);
        when(tenantMapper.countOwnedFreeTeamTenants(10L)).thenReturn(1L);
        ClientException capEx = assertThrows(ClientException.class, () -> service.createTenant(10L, createReq));
        assertEquals(com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_FREE_TEAM_LIMIT_EXCEEDED.code(),
                capEx.getErrorCode());

        when(tenantMapper.countOwnedFreeTeamTenants(10L)).thenReturn(0L);
        when(tenantMapper.insert(any(TenantDO.class))).thenReturn(1);
        when(userTenantService.createUserTenant(any(), any(), any())).thenReturn(true);
        assertEquals(Boolean.TRUE, service.createTenant(10L, createReq));

        // 2. sendNotificationInTenant：FREE 拒绝；STANDARD 按套餐上限 5 截断配置值 50
        TenantDO freeTeam = new TenantDO();
        freeTeam.setTenantId(20L);
        freeTeam.setType("TEAM");
        freeTeam.setPlanTier("FREE");
        freeTeam.setStatus(1);
        freeTeam.setDelFlag(0);
        when(tenantMapper.selectOne(any())).thenReturn(freeTeam);
        when(validation.validateTenantTeamActive(20L, com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum.TENANT_PERMISSION_DENIED))
                .thenReturn(freeTeam);
        when(userTenantService.isUserJoinedTenant(10L, 20L)).thenReturn(true);
        when(userTenantService.getRoleByUserIdAndTenantId(10L, 20L)).thenReturn("ADMIN");
        var notifyReq = new com.yonagi.verse.modules.tenant.web.dto.TenantSendNotificationReqDTO();
        notifyReq.setReceiverType(1);
        notifyReq.setSeverity("INFO");
        notifyReq.setTitle("公告");
        notifyReq.setContent("内容");
        ClientException freeNotify = assertThrows(ClientException.class,
                () -> service.sendNotificationInTenant(10L, 20L, notifyReq));
        assertEquals(com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(),
                freeNotify.getErrorCode());

        freeTeam.setPlanTier("STANDARD");
        UserTenantDO member = new UserTenantDO();
        member.setUserId(30L);
        when(userTenantService.getTenantAllMembers(20L)).thenReturn(List.of(member));
        assertEquals(Boolean.TRUE, service.sendNotificationInTenant(10L, 20L, notifyReq));
        verify(notificationPort).sendAnnouncementSync(
                org.mockito.ArgumentMatchers.eq(20L), org.mockito.ArgumentMatchers.eq("INFO"),
                org.mockito.ArgumentMatchers.eq("公告"), org.mockito.ArgumentMatchers.eq("内容"),
                org.mockito.ArgumentMatchers.eq(10L), org.mockito.ArgumentMatchers.eq(List.of(30L)),
                org.mockito.ArgumentMatchers.eq(5));
    }
}
