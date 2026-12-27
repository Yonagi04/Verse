package com.yonagi.verse.modules.tenant.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import com.yonagi.verse.common.async.api.DomainEventPublisher;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TeamAdminQueryAccess;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantBudgetInitializer;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantNotificationPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator;
import com.yonagi.verse.modules.tenant.api.TenantSettingsUpdateReqDTO;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.TenantInviteDO;
import com.yonagi.verse.modules.tenant.infra.entity.TenantJoinRequestDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantInviteMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantJoinRequestMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import com.yonagi.verse.modules.tenant.web.dto.TenantCreateReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInviteReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInviteRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantMemberRoleUpdateReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantSendNotificationReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantUpdateReqDTO;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.redisson.api.RBloomFilter;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TenantOpenApiSecurityHardeningTest {

    @BeforeAll
    static void initLambdaTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "tenant-openapi-test");
        TableInfoHelper.initTableInfo(assistant, TenantDO.class);
        TableInfoHelper.initTableInfo(assistant, UserTenantDO.class);
        TableInfoHelper.initTableInfo(assistant, TenantInviteDO.class);
        TableInfoHelper.initTableInfo(assistant, TenantJoinRequestDO.class);
    }

    @Test
    void tenantAccessPolicyChecksMembershipBeforeTenantTypeToPreventPersonalTenantEnumeration() {
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantMapper userTenantMapper = mock(UserTenantMapper.class);
        TenantAccessPolicy policy = new TenantAccessPolicy(tenantMapper, userTenantMapper);

        TenantDO personal = tenant(100L, "PERSONAL", "FREE");
        when(tenantMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(personal);
        when(userTenantMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(null);

        ClientException nonMemberOnPersonal = assertThrows(ClientException.class,
                () -> policy.requireTeamAdminEntity(9L, 100L, TenantErrorCodeEnum.INVITE_CODE_CAN_NOT_GENE));
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_JOINED.code(), nonMemberOnPersonal.getErrorCode());

        ClientException nonMemberTeamMember = assertThrows(ClientException.class,
                () -> policy.requireTeamMemberEntity(9L, 100L));
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_JOINED.code(), nonMemberTeamMember.getErrorCode());

        // When user IS member of PERSONAL tenant, only then reveal not-team error.
        when(userTenantMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(membership(1L, 100L, "SUPER_ADMIN"));
        ClientException memberOnPersonal = assertThrows(ClientException.class,
                () -> policy.requireTeamAdminEntity(1L, 100L, TenantErrorCodeEnum.INVITE_CODE_CAN_NOT_GENE));
        assertEquals(TenantErrorCodeEnum.INVITE_CODE_CAN_NOT_GENE.code(), memberOnPersonal.getErrorCode());

        // TEAM tenant with MEMBER role must be rejected by requireTeamAdminEntity.
        TenantDO team = tenant(200L, "TEAM", "STANDARD");
        when(tenantMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(team);
        when(userTenantMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(membership(2L, 200L, "MEMBER"));
        ClientException memberOnTeam = assertThrows(ClientException.class,
                () -> policy.requireTeamAdminEntity(2L, 200L));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), memberOnTeam.getErrorCode());

        // TEAM tenant with ADMIN role succeeds.
        when(userTenantMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(membership(3L, 200L, "ADMIN"));
        assertEquals(200L, policy.requireTeamAdminEntity(3L, 200L).getTenantId());
        assertEquals(200L, policy.requireTeamAdmin(3L, 200L, null).tenantId());
        assertEquals(200L, policy.requireTeamMemberEntity(3L, 200L).getTenantId());

        // Member on PERSONAL tenant rejected by requireTeamMemberEntity & requireTeamAdminEntity with null notTeamError
        when(tenantMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(personal);
        when(userTenantMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(membership(1L, 100L, "SUPER_ADMIN"));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class, () -> policy.requireTeamMemberEntity(1L, 100L)).getErrorCode());
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class, () -> policy.requireTeamAdminEntity(1L, 100L, null))
                        .getErrorCode());
    }

    @Test
    void teamAdminQueryAccessEnforcesTeamAdminBeforeCacheHit() {
        TenantAccessPort port = mock(TenantAccessPort.class);
        TeamAdminQueryAccess access = new TeamAdminQueryAccess(port);
        doThrow(new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED))
                .when(port).requireTeamAdmin(2L, 200L);

        ClientException ex = assertThrows(ClientException.class, () -> access.check(new Object[]{2L, 200L, 1, 20}));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), ex.getErrorCode());
        verify(port).requireTeamAdmin(2L, 200L);

        access.check(new Object[]{1L, 200L, 1, 20});
        verify(port).requireTeamAdmin(1L, 200L);
    }

    @Test
    void listAndCreateForOpenApiAreStatelessWithoutMutatingActiveTenant() {
        TenantAccessPolicy tenantAccess = mock(TenantAccessPolicy.class);
        TenantMapper tenantMapper = mock(TenantMapper.class);
        TenantBudgetInitializer budgets = mock(TenantBudgetInitializer.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        UserDirectoryPort userDirectory = mock(UserDirectoryPort.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        CurrentTenantStateService currentTenantState = mock(CurrentTenantStateService.class);
        TenantCrudService service = new TenantCrudService(
                tenantAccess, tenantMapper, budgets, userTenantService, userDirectory,
                redis, mock(), mock(TenantNotificationPort.class), mock(TenantValidationHelper.class),
                mock(TenantMediaService.class), currentTenantState, mock(TenantActivityRecorder.class));

        UserTenantDO rel = membership(10L, 200L, "ADMIN");
        rel.setJoinedAt(new Date(1700000000000L));
        when(userTenantService.listActiveMembershipsForOpenApi(10L, 100L)).thenReturn(List.of(rel));
        when(tenantMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(tenant(200L, "TEAM", "STANDARD")));

        List<TenantInfoListRespDTO> rows = service.listTenantsForOpenApi(10L);
        assertEquals(1, rows.size());
        assertEquals(200L, rows.get(0).getTenantId());
        assertFalse(rows.get(0).isCurrent());
        verifyNoInteractions(currentTenantState);
        verifyNoInteractions(userDirectory);

        when(userDirectory.lockActiveUserForUpdate(10L))
                .thenReturn(Optional.of(new UserDirectoryPort.UserContactView(
                        10L, "alice", "Alice", null, null, null, null, 1, 0, null)));
        when(userTenantService.getUserJoinedTenantCount(10L)).thenReturn(1L);
        when(tenantMapper.countOwnedFreeTeamTenants(10L)).thenReturn(0L);
        when(tenantMapper.insert(any(TenantDO.class))).thenReturn(1);
        when(userTenantService.createUserTenant(anyLong(), anyLong(), anyString())).thenReturn(Boolean.TRUE);

        TenantCreateReqDTO createReq = new TenantCreateReqDTO();
        createReq.setName("OpenAPI Team");
        createReq.setDescription("  desc  ");
        TenantInfoRespDTO created = service.createTeamTenantForOpenApi(10L, createReq);

        assertNotNull(created.getTenantId());
        assertEquals("OpenAPI Team", created.getName());
        assertEquals("desc", created.getDescription());
        assertEquals("TEAM", created.getType());
        assertEquals("SUPER_ADMIN", created.getRole());
        verify(userDirectory, never()).updateLastActiveTenantId(anyLong(), anyLong());
    }

    @Test
    void patchAndUpdateTenantEnforceAdminRoleAndThreeStatePatchSemantics() {
        TenantAccessPolicy tenantAccess = mock(TenantAccessPolicy.class);
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        TenantActivityRecorder recorder = mock(TenantActivityRecorder.class);
        TenantCrudService service = new TenantCrudService(
                tenantAccess, tenantMapper, mock(TenantBudgetInitializer.class), userTenantService,
                mock(UserDirectoryPort.class), redis, mock(), mock(TenantNotificationPort.class),
                mock(TenantValidationHelper.class), mock(TenantMediaService.class),
                mock(CurrentTenantStateService.class), recorder);

        // Empty patch & blank name rejected before DB lock.
        ClientException emptyEx = assertThrows(ClientException.class,
                () -> service.patchTenantProfile(1L, 200L, false, null, false, null));
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(), emptyEx.getErrorCode());

        ClientException blankNameEx = assertThrows(ClientException.class,
                () -> service.patchTenantProfile(1L, 200L, true, "   ", false, null));
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(), blankNameEx.getErrorCode());

        TenantDO existing = tenant(200L, "TEAM", "STANDARD");
        existing.setName("Old Name");
        existing.setDescription("Old Desc");
        existing.setSettingsVersion(5L);
        when(tenantMapper.selectActiveTenantForUpdate(200L)).thenReturn(existing);

        // MEMBER rejected on both patchTenantProfile and console updateTenant.
        when(tenantAccess.membership(2L, 200L)).thenReturn(membership(2L, 200L, "MEMBER"));
        ClientException memberPatch = assertThrows(ClientException.class,
                () -> service.patchTenantProfile(2L, 200L, true, "New", false, null));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), memberPatch.getErrorCode());

        TenantUpdateReqDTO updateReq = new TenantUpdateReqDTO();
        updateReq.setName("New");
        ClientException memberUpdate = assertThrows(ClientException.class,
                () -> service.updateTenant(2L, 200L, updateReq));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), memberUpdate.getErrorCode());

        // ADMIN updating only name preserves description; explicitly passing null description clears it.
        when(tenantAccess.membership(1L, 200L)).thenReturn(membership(1L, 200L, "ADMIN"));
        when(tenantMapper.update(any(LambdaUpdateWrapper.class))).thenReturn(1);
        when(userTenantService.countActiveMembers(200L)).thenReturn(3L);

        TenantInfoRespDTO nameOnly = service.patchTenantProfile(1L, 200L, true, " Renamed ", false, null);
        assertEquals("Renamed", nameOnly.getName());
        assertEquals("Old Desc", nameOnly.getDescription());

        TenantInfoRespDTO clearedDesc = service.patchTenantProfile(1L, 200L, false, null, true, "   ");
        assertEquals("Old Name", clearedDesc.getName());
        assertNull(clearedDesc.getDescription());
    }

    @Test
    void sendNotificationValidatesEnumsAdminRoleAndPlanEntitlement() {
        TenantAccessPolicy tenantAccess = mock(TenantAccessPolicy.class);
        TenantCrudService service = new TenantCrudService(
                tenantAccess, mock(TenantMapper.class), mock(TenantBudgetInitializer.class),
                mock(UserTenantService.class), mock(UserDirectoryPort.class), mock(StringRedisTemplate.class),
                mock(), mock(TenantNotificationPort.class), mock(TenantValidationHelper.class),
                mock(TenantMediaService.class), mock(CurrentTenantStateService.class),
                mock(TenantActivityRecorder.class));

        TenantSendNotificationReqDTO badSeverity = new TenantSendNotificationReqDTO();
        badSeverity.setSeverity("DEBUG");
        badSeverity.setTitle("t");
        badSeverity.setContent("c");
        badSeverity.setReceiverType(1);
        ClientException sevEx = assertThrows(ClientException.class,
                () -> service.sendNotificationInTenant(1L, 200L, badSeverity));
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(), sevEx.getErrorCode());

        TenantSendNotificationReqDTO badReceiver = new TenantSendNotificationReqDTO();
        badReceiver.setSeverity("INFO");
        badReceiver.setTitle("t");
        badReceiver.setContent("c");
        badReceiver.setReceiverType(4);
        ClientException recEx = assertThrows(ClientException.class,
                () -> service.sendNotificationInTenant(1L, 200L, badReceiver));
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(), recEx.getErrorCode());

        TenantSendNotificationReqDTO valid = new TenantSendNotificationReqDTO();
        valid.setSeverity("INFO");
        valid.setTitle("Notice");
        valid.setContent("Body");
        valid.setReceiverType(1);
        when(tenantAccess.requireTeamAdminEntity(1L, 200L, TenantErrorCodeEnum.TENANT_PERMISSION_DENIED))
                .thenReturn(tenant(200L, "TEAM", "FREE"));
        ClientException planEx = assertThrows(ClientException.class,
                () -> service.sendNotificationInTenant(1L, 200L, valid));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), planEx.getErrorCode());
    }

    @Test
    void tenantSettingsUpdateReturnsNotJoinedForNonMemberAndPermissionDeniedForMember() {
        TenantAccessPolicy tenantAccess = mock(TenantAccessPolicy.class);
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantMapper userTenantMapper = mock(UserTenantMapper.class);
        TenantSettingsService service = new TenantSettingsService(
                tenantAccess, tenantMapper, userTenantMapper,
                mock(StringRedisTemplate.class), mock(TenantRateLimitInvalidator.class),
                mock(TenantActivityRecorder.class));

        when(tenantMapper.selectActiveTenantForUpdate(200L)).thenReturn(tenant(200L, "TEAM", "STANDARD"));
        when(userTenantMapper.lockActiveJoiningUser(9L)).thenReturn(9L);
        when(userTenantMapper.selectActiveMembershipForUpdate(9L, 200L)).thenReturn(null);

        ClientException nonMember = assertThrows(ClientException.class,
                () -> service.updateSettings(9L, 200L, new TenantSettingsUpdateReqDTO()));
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_JOINED.code(), nonMember.getErrorCode());

        when(userTenantMapper.lockActiveJoiningUser(2L)).thenReturn(2L);
        when(userTenantMapper.selectActiveMembershipForUpdate(2L, 200L)).thenReturn(membership(2L, 200L, "MEMBER"));
        ClientException member = assertThrows(ClientException.class,
                () -> service.updateSettings(2L, 200L, new TenantSettingsUpdateReqDTO()));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), member.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void inviteServiceEnforcesAdminRoleRejectsPastExpiryAndPopulatesInviteId() {
        TenantAccessPolicy tenantAccess = mock(TenantAccessPolicy.class);
        TenantInviteMapper inviteMapper = mock(TenantInviteMapper.class);
        RBloomFilter<String> bloom = mock(RBloomFilter.class);
        TenantInviteService service = new TenantInviteService(
                tenantAccess, mock(TenantInviteAccessPolicy.class), inviteMapper, mock(TenantMapper.class),
                mock(TenantValidationHelper.class), mock(UserTenantService.class), mock(StringRedisTemplate.class),
                bloom, mock(DomainEventPublisher.class), mock(TenantActivityRecorder.class));

        TenantInviteReqDTO past = new TenantInviteReqDTO();
        past.setExpireAt(new Date(System.currentTimeMillis() - 60_000L));
        ClientException pastEx = assertThrows(ClientException.class, () -> service.inviteUser(1L, 200L, past));
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(), pastEx.getErrorCode());

        doThrow(new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED))
                .when(tenantAccess).requireTeamAdmin(2L, 200L);
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class, () -> service.listTenantInviteCodes(2L, 200L, 1, 20)).getErrorCode());

        doThrow(new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED))
                .when(tenantAccess).requireTeamAdminEntity(2L, 200L, TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class, () -> service.deactivateInviteCode(2L, 200L, 10L)).getErrorCode());
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class, () -> service.activateInviteCode(2L, 200L, 10L)).getErrorCode());

        // Null requestParam (permanent invite) succeeds for ADMIN and sets inviteId from generated PK.
        when(tenantAccess.requireTeamAdminEntity(1L, 200L, TenantErrorCodeEnum.INVITE_CODE_CAN_NOT_GENE))
                .thenReturn(tenant(200L, "TEAM", "STANDARD"));
        when(inviteMapper.selectCount(any(LambdaQueryWrapper.class))).thenReturn(0L);
        when(bloom.contains(anyString())).thenReturn(false);
        doAnswer(inv -> {
            TenantInviteDO entity = inv.getArgument(0);
            entity.setId(777L);
            return 1;
        }).when(inviteMapper).insert(any(TenantInviteDO.class));

        TenantInviteRespDTO created = service.inviteUser(1L, 200L, null);
        assertEquals(777L, created.getInviteId());
        assertNull(created.getExpiresAt());
    }

    @Test
    void approvalServiceEnforcesAdminAndAntiEnumerationAndNullSafeReject() {
        TenantAccessPolicy tenantAccess = mock(TenantAccessPolicy.class);
        TenantJoinRequestMapper joinRequestMapper = mock(TenantJoinRequestMapper.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        TenantApprovalService service = new TenantApprovalService(
                tenantAccess, joinRequestMapper, mock(TenantValidationHelper.class), userTenantService,
                mock(StringRedisTemplate.class), mock(TenantNotificationPort.class), mock(TenantInviteService.class),
                mock(UserDirectoryPort.class), mock(TenantInviteMapper.class), mock(TenantActivityRecorder.class));

        // approveJoinRequest: non-member on PERSONAL tenant gets TENANT_NOT_JOINED before TEAM check.
        when(tenantAccess.lockActiveTenantForUpdateEntity(100L)).thenReturn(tenant(100L, "PERSONAL", "FREE"));
        when(userTenantService.isUserJoinedTenant(9L, 100L)).thenReturn(Boolean.FALSE);
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_JOINED.code(),
                assertThrows(ClientException.class, () -> service.approveJoinRequest(9L, 100L, 50L)).getErrorCode());

        // approveJoinRequest: MEMBER on TEAM tenant gets TENANT_PERMISSION_DENIED.
        when(tenantAccess.lockActiveTenantForUpdateEntity(200L)).thenReturn(tenant(200L, "TEAM", "STANDARD"));
        when(userTenantService.isUserJoinedTenant(2L, 200L)).thenReturn(Boolean.TRUE);
        when(userTenantService.getRoleByUserIdAndTenantId(2L, 200L)).thenReturn("MEMBER");
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class, () -> service.approveJoinRequest(2L, 200L, 50L)).getErrorCode());

        // listJoinRequests & getUnreviewedJoinReqCount enforce requireTeamAdmin.
        doThrow(new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED))
                .when(tenantAccess).requireTeamAdmin(2L, 200L);
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class, () -> service.listJoinRequests(2L, 200L, 1, 20)).getErrorCode());
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class, () -> service.getUnreviewedJoinReqCount(2L, 200L)).getErrorCode());

        // rejectJoinRequest allows null body (empty reject payload).
        when(tenantAccess.requireTeamAdminEntity(1L, 200L, TenantErrorCodeEnum.TENANT_PERMISSION_DENIED))
                .thenReturn(tenant(200L, "TEAM", "STANDARD"));
        TenantJoinRequestDO pending = new TenantJoinRequestDO();
        pending.setRequestId(50L);
        pending.setTenantId(200L);
        pending.setUserId(88L);
        pending.setStatus("PENDING");
        when(joinRequestMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(pending);
        when(joinRequestMapper.update(any(LambdaUpdateWrapper.class))).thenReturn(1);
        assertTrue(service.rejectJoinRequest(1L, 200L, 50L, null));
    }

    @Test
    void membershipServiceChecksMembershipBeforeTeamTypeAndValidatesRole() {
        TenantAccessPolicy tenantAccess = mock(TenantAccessPolicy.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        TenantMapper tenantMapper = mock(TenantMapper.class);
        TenantMembershipService service = new TenantMembershipService(
                tenantAccess, userTenantService, mock(UserDirectoryPort.class), tenantMapper,
                mock(TenantValidationHelper.class), mock(TenantNotificationPort.class),
                mock(TenantInviteService.class), mock(TenantApprovalService.class),
                mock(CurrentTenantStateService.class), mock(StringRedisTemplate.class),
                mock(TenantActivityRecorder.class));

        TenantMemberRoleUpdateReqDTO badRole = new TenantMemberRoleUpdateReqDTO();
        badRole.setNewRole("OWNER");
        assertEquals(TenantErrorCodeEnum.TENANT_MEMBER_ROLE_ERROR.code(),
                assertThrows(ClientException.class, () -> service.updateMemberRole(1L, 200L, 3L, badRole)).getErrorCode());

        // Non-member on PERSONAL tenant must receive TENANT_NOT_JOINED (not TENANT_MEMBER_CAN_NOT_UPDATE/REMOVE).
        TenantDO personal = tenant(100L, "PERSONAL", "FREE");
        when(tenantMapper.selectActiveTenantForUpdate(100L)).thenReturn(personal);
        when(userTenantService.isUserJoinedTenant(9L, 100L)).thenReturn(Boolean.FALSE);

        TenantMemberRoleUpdateReqDTO validRole = new TenantMemberRoleUpdateReqDTO();
        validRole.setNewRole("ADMIN");
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_JOINED.code(),
                assertThrows(ClientException.class, () -> service.updateMemberRole(9L, 100L, 3L, validRole)).getErrorCode());
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_JOINED.code(),
                assertThrows(ClientException.class, () -> service.removeMember(9L, 100L, 3L)).getErrorCode());

        // Ordinary MEMBER must be rejected BEFORE querying target member existence (prevents member probing)
        // and removeMember must lock the tenant row FOR UPDATE before reading roles.
        TenantDO team = tenant(200L, "TEAM", "STANDARD");
        when(tenantMapper.selectActiveTenantForUpdate(200L)).thenReturn(team);
        when(userTenantService.isUserJoinedTenant(2L, 200L)).thenReturn(Boolean.TRUE);
        when(userTenantService.getRoleByUserIdAndTenantId(2L, 200L)).thenReturn("MEMBER");

        assertEquals(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_UPDATE.code(),
                assertThrows(ClientException.class, () -> service.updateMemberRole(2L, 200L, 999L, validRole)).getErrorCode());
        assertEquals(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_REMOVE.code(),
                assertThrows(ClientException.class, () -> service.removeMember(2L, 200L, 999L)).getErrorCode());
        verify(userTenantService, never()).isUserJoinedTenant(999L, 200L);

        InOrder removeLockOrder = org.mockito.Mockito.inOrder(tenantMapper, userTenantService);
        removeLockOrder.verify(tenantMapper).selectActiveTenantForUpdate(200L);
        removeLockOrder.verify(userTenantService).getRoleByUserIdAndTenantId(2L, 200L);

        // Null requestParam, missing locked tenant, and PERSONAL tenant for joined member
        assertEquals(TenantErrorCodeEnum.TENANT_MEMBER_ROLE_ERROR.code(),
                assertThrows(ClientException.class, () -> service.updateMemberRole(1L, 200L, 3L, null)).getErrorCode());
        when(tenantMapper.selectActiveTenantForUpdate(999L)).thenReturn(null);
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_EXIST.code(),
                assertThrows(ClientException.class,
                        () -> service.updateMemberRole(1L, 999L, 3L, validRole)).getErrorCode());
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_EXIST.code(),
                assertThrows(ClientException.class, () -> service.removeMember(1L, 999L, 3L)).getErrorCode());

        when(tenantMapper.selectActiveTenantForUpdate(100L)).thenReturn(personal);
        when(userTenantService.isUserJoinedTenant(1L, 100L)).thenReturn(Boolean.TRUE);
        assertEquals(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_UPDATE.code(),
                assertThrows(ClientException.class,
                        () -> service.updateMemberRole(1L, 100L, 3L, validRole)).getErrorCode());
        assertEquals(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_REMOVE.code(),
                assertThrows(ClientException.class, () -> service.removeMember(1L, 100L, 3L)).getErrorCode());
    }

    @Test
    void coversTenantCrudMissingLockNullVersionNotificationValidationAndUserTenantOpenApiList() {
        TenantAccessPolicy tenantAccess = mock(TenantAccessPolicy.class);
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        TenantCrudService service = new TenantCrudService(
                tenantAccess, tenantMapper, mock(TenantBudgetInitializer.class), userTenantService,
                mock(UserDirectoryPort.class), mock(StringRedisTemplate.class), mock(),
                mock(TenantNotificationPort.class), mock(TenantValidationHelper.class),
                mock(TenantMediaService.class), mock(CurrentTenantStateService.class),
                mock(TenantActivityRecorder.class));

        // Missing tenant after lock -> TENANT_NOT_EXIST
        when(tenantMapper.selectActiveTenantForUpdate(404L)).thenReturn(null);
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_EXIST.code(),
                assertThrows(ClientException.class,
                        () -> service.patchTenantProfile(1L, 404L, true, "Name", false, null)).getErrorCode());

        // Legacy updateTenant happy path with null settingsVersion & unchanged description
        TenantDO existing = tenant(200L, "TEAM", "STANDARD");
        existing.setName("Old");
        existing.setDescription("Same");
        existing.setSettingsVersion(null);
        when(tenantMapper.selectActiveTenantForUpdate(200L)).thenReturn(existing);
        when(tenantAccess.membership(1L, 200L)).thenReturn(membership(1L, 200L, "ADMIN"));
        when(tenantMapper.update(any(LambdaUpdateWrapper.class))).thenReturn(1);
        when(userTenantService.countActiveMembers(200L)).thenReturn(2L);

        TenantUpdateReqDTO updateReq = new TenantUpdateReqDTO();
        updateReq.setName("Updated");
        updateReq.setDescription("Same");
        assertTrue(service.updateTenant(1L, 200L, updateReq));

        // No-op patch (both name and description unchanged) skips version bump
        TenantInfoRespDTO noop = service.patchTenantProfile(1L, 200L, true, "Old", true, "Same");
        assertEquals("Old", noop.getName());

        // sendNotificationInTenant null req, null receiverType, 0 receiverType
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class,
                        () -> service.sendNotificationInTenant(1L, 200L, null)).getErrorCode());
        TenantSendNotificationReqDTO nullRec = new TenantSendNotificationReqDTO();
        nullRec.setSeverity("INFO");
        nullRec.setReceiverType(null);
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class,
                        () -> service.sendNotificationInTenant(1L, 200L, nullRec)).getErrorCode());
        nullRec.setReceiverType(0);
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class,
                        () -> service.sendNotificationInTenant(1L, 200L, nullRec)).getErrorCode());

        // TenantApprovalService: null operatorRole rejected; listJoinRequests & getUnreviewedJoinReqCount pass
        TenantJoinRequestMapper joinRequestMapper = mock(TenantJoinRequestMapper.class);
        TenantApprovalService approvalService = new TenantApprovalService(
                tenantAccess, joinRequestMapper, mock(TenantValidationHelper.class), userTenantService,
                mock(StringRedisTemplate.class), mock(TenantNotificationPort.class), mock(TenantInviteService.class),
                mock(UserDirectoryPort.class), mock(TenantInviteMapper.class), mock(TenantActivityRecorder.class));
        when(tenantAccess.lockActiveTenantForUpdateEntity(200L)).thenReturn(tenant(200L, "TEAM", "STANDARD"));
        when(userTenantService.isUserJoinedTenant(5L, 200L)).thenReturn(Boolean.TRUE);
        when(userTenantService.getRoleByUserIdAndTenantId(5L, 200L)).thenReturn(null);
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class,
                        () -> approvalService.approveJoinRequest(5L, 200L, 50L)).getErrorCode());

        when(joinRequestMapper.selectPageByTenantId(any(), org.mockito.ArgumentMatchers.eq(200L)))
                .thenReturn(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 20, 0));
        assertEquals(0L, approvalService.listJoinRequests(1L, 200L, 1, 20).getTotal());
        when(joinRequestMapper.selectCount(any())).thenReturn(3L);
        assertEquals(3L, approvalService.getUnreviewedJoinReqCount(1L, 200L));

        // UserTenantService.listActiveMembershipsForOpenApi delegates paged query
        UserTenantMapper userTenantMapper = mock(UserTenantMapper.class);
        UserTenantService realUserTenantService = new UserTenantService(
                userTenantMapper, mock(StringRedisTemplate.class));
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<UserTenantDO> utPage =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 100);
        utPage.setRecords(List.of(membership(10L, 200L, "ADMIN")));
        when(userTenantMapper.selectPage(any(), any())).thenReturn(utPage);
        List<UserTenantDO> memberships = realUserTenantService.listActiveMembershipsForOpenApi(10L, 100L);
        assertEquals(1, memberships.size());
        assertEquals(200L, memberships.get(0).getTenantId());
    }

    private TenantDO tenant(Long id, String type, String planTier) {
        TenantDO t = new TenantDO();
        t.setTenantId(id);
        t.setName("Tenant-" + id);
        t.setType(type);
        t.setPlanTier(planTier);
        t.setStatus(1);
        t.setDelFlag(0);
        t.setSettingsVersion(1L);
        return t;
    }

    private UserTenantDO membership(Long userId, Long tenantId, String role) {
        UserTenantDO rel = new UserTenantDO();
        rel.setUserId(userId);
        rel.setTenantId(tenantId);
        rel.setRole(role);
        return rel;
    }
}
