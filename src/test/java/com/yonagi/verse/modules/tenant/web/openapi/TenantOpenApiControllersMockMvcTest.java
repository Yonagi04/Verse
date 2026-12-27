package com.yonagi.verse.modules.tenant.web.openapi;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.OpenApiExceptionHandler;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import com.yonagi.verse.common.web.OpenApiRequestIds;
import com.yonagi.verse.common.web.OpenApiResponseAdvice;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantSettingsRespDTO;
import com.yonagi.verse.modules.tenant.service.TenantActivityQueryService;
import com.yonagi.verse.modules.tenant.service.TenantApprovalService;
import com.yonagi.verse.modules.tenant.service.TenantCrudService;
import com.yonagi.verse.modules.tenant.service.TenantInviteService;
import com.yonagi.verse.modules.tenant.service.TenantMembershipService;
import com.yonagi.verse.modules.tenant.service.TenantOverviewService;
import com.yonagi.verse.modules.tenant.service.TenantPlanQueryService;
import com.yonagi.verse.modules.tenant.service.TenantSettingsService;
import com.yonagi.verse.modules.tenant.web.dto.TenantActivityItemRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantActivityListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInviteListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInviteRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinReqListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantMembersListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantOverviewRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanRespDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;

import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TenantOpenApiControllersMockMvcTest {

    private static final String ISO_SHANGHAI_PATTERN = "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\+08:00$";

    private TenantCrudService tenantCrudService;
    private TenantOverviewService tenantOverviewService;
    private TenantMembershipService tenantMembershipService;
    private TenantInviteService tenantInviteService;
    private TenantApprovalService tenantApprovalService;
    private TenantSettingsService tenantSettingsService;
    private TenantPlanQueryService tenantPlanQueryService;
    private TenantActivityQueryService tenantActivityQueryService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        tenantCrudService = mock(TenantCrudService.class);
        tenantOverviewService = mock(TenantOverviewService.class);
        tenantMembershipService = mock(TenantMembershipService.class);
        tenantInviteService = mock(TenantInviteService.class);
        tenantApprovalService = mock(TenantApprovalService.class);
        tenantSettingsService = mock(TenantSettingsService.class);
        tenantPlanQueryService = mock(TenantPlanQueryService.class);
        tenantActivityQueryService = mock(TenantActivityQueryService.class);

        OpenApiHttpStatusMapper statusMapper = new OpenApiHttpStatusMapper(
                List.of(new TenantOpenApiErrorStatusContributor()));

        mvc = MockMvcBuilders.standaloneSetup(
                        new TenantOpenApiController(tenantCrudService, tenantOverviewService),
                        new TenantMemberOpenApiController(tenantMembershipService),
                        new TenantInviteOpenApiController(tenantInviteService),
                        new TenantApprovalOpenApiController(tenantApprovalService),
                        new TenantGovernanceOpenApiController(
                                tenantSettingsService, tenantPlanQueryService, tenantActivityQueryService))
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver())
                .setControllerAdvice(new OpenApiExceptionHandler(statusMapper), new OpenApiResponseAdvice())
                .build();

        UserContextHolder.set(new UserContext().setUserId(100L).setUsername("alice"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void tenantCoreLifecycleOverviewAndNotificationEndpoints() throws Exception {
        // #1 GET /openapi/v1/tenants
        TenantInfoListRespDTO summary = new TenantInfoListRespDTO();
        summary.setTenantId(2001L);
        summary.setName("Acme Team");
        summary.setType("TEAM");
        summary.setPlanTier("STANDARD");
        summary.setRole("ADMIN");
        summary.setJoinedAt(Date.from(Instant.parse("2026-12-01T02:00:00Z")));
        when(tenantCrudService.listTenantsForOpenApi(100L)).thenReturn(List.of(summary));

        mvc.perform(get("/openapi/v1/tenants"))
                .andExpect(status().isOk())
                .andExpect(header().exists(OpenApiRequestIds.HEADER_NAME))
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.requestId").isNotEmpty())
                .andExpect(jsonPath("$.data[0].tenantId").value("2001"))
                .andExpect(jsonPath("$.data[0].joinedAt").value("2026-12-01T10:00:00+08:00"));

        // #1b GET /openapi/v1/tenants filters by allowedTenantIds without mutating cached source list
        TenantInfoListRespDTO otherTenant = new TenantInfoListRespDTO();
        otherTenant.setTenantId(2099L);
        otherTenant.setName("Other Team");
        otherTenant.setType("TEAM");
        otherTenant.setPlanTier("FREE");
        otherTenant.setRole("MEMBER");
        otherTenant.setJoinedAt(Date.from(Instant.parse("2026-11-01T02:00:00Z")));
        List<TenantInfoListRespDTO> cachedSource = new java.util.ArrayList<>(List.of(summary, otherTenant));
        when(tenantCrudService.listTenantsForOpenApi(100L)).thenReturn(cachedSource);
        UserContextHolder.set(new UserContext()
                .setUserId(100L)
                .setUsername("alice")
                .setOpenApiAllowedTenantIds(java.util.Set.of(2001L)));
        mvc.perform(get("/openapi/v1/tenants"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].tenantId").value("2001"));
        org.junit.jupiter.api.Assertions.assertEquals(2, cachedSource.size());
        UserContextHolder.set(new UserContext().setUserId(100L).setUsername("alice"));

        // #2 POST /openapi/v1/tenants -> 201 Created
        TenantInfoRespDTO created = detail(2002L, "New Team", "Desc", 1);
        when(tenantCrudService.createTeamTenantForOpenApi(eq(100L), any())).thenReturn(created);
        mvc.perform(post("/openapi/v1/tenants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"New Team\",\"description\":\"Desc\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.tenantId").value("2002"))
                .andExpect(jsonPath("$.data.auditEnabled").value(true));

        // #3 GET /openapi/v1/tenants/{tenantId}
        when(tenantCrudService.getTenantInfo(100L, 2002L)).thenReturn(created);
        mvc.perform(get("/openapi/v1/tenants/2002"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value("2002"))
                .andExpect(jsonPath("$.data.auditEnabled").value(true));

        // #4 PATCH /openapi/v1/tenants/{tenantId} (3-state description explicit null, name omitted)
        TenantInfoRespDTO patched = detail(2002L, "New Team", null, 0);
        when(tenantCrudService.patchTenantProfile(100L, 2002L, false, null, true, null)).thenReturn(patched);
        mvc.perform(patch("/openapi/v1/tenants/2002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"description\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value("2002"))
                .andExpect(jsonPath("$.data.auditEnabled").value(false));
        verify(tenantCrudService).patchTenantProfile(100L, 2002L, false, null, true, null);

        // #5 GET /openapi/v1/tenants/{tenantId}/overview (including recentActivities timestamp normalization)
        TenantOverviewRespDTO.Activity actItem = new TenantOverviewRespDTO.Activity();
        actItem.setType("MEMBER_JOINED");
        actItem.setTitle("Alice joined");
        actItem.setOccurredAt("2026-12-25T02:30:00Z");
        TenantOverviewRespDTO.Detail overview = new TenantOverviewRespDTO.Detail();
        overview.setTenantId(2002L);
        overview.setMemberCount(5L);
        overview.setAvailableServiceCount(3L);
        overview.setPendingJoinRequestCount(1L);
        overview.setFrom("2026-11-25T00:00:00Z");
        overview.setTo("2026-12-25T00:00:00Z");
        overview.setUpdatedAt("2026-12-25T03:00:00Z");
        overview.setDataDelayMinutes(5);
        overview.setRecentActivities(List.of(actItem));
        when(tenantOverviewService.detail(100L, 2002L)).thenReturn(overview);
        mvc.perform(get("/openapi/v1/tenants/2002/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value("2002"))
                .andExpect(jsonPath("$.data.from").value("2026-11-25T08:00:00+08:00"))
                .andExpect(jsonPath("$.data.updatedAt").value("2026-12-25T11:00:00+08:00"))
                .andExpect(jsonPath("$.data.recentActivities[0].occurredAt").value("2026-12-25T10:30:00+08:00"));

        // #6 POST /openapi/v1/tenants/{tenantId}/notifications -> 201 Created + 400 validation
        when(tenantCrudService.sendNotificationInTenant(eq(100L), eq(2002L), any())).thenReturn(Boolean.TRUE);
        mvc.perform(post("/openapi/v1/tenants/2002/notifications")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"severity\":\"INFO\",\"title\":\"Maint\",\"content\":\"Tonight\",\"receiverType\":1}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.sent").value(true));

        mvc.perform(post("/openapi/v1/tenants/2002/notifications")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"severity\":\"INVALID\",\"title\":\"Maint\",\"content\":\"Tonight\",\"receiverType\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("A000001"));
    }

    @Test
    void memberGovernanceEndpoints() throws Exception {
        // #7 GET /openapi/v1/tenants/{tenantId}/members
        TenantMembersListRespDTO.TenantMemberInfo member = new TenantMembersListRespDTO.TenantMemberInfo();
        member.setUserId(301L);
        member.setUsername("bob");
        member.setNickname("Bob");
        member.setRole("MEMBER");
        member.setJoinedAt(Date.from(Instant.parse("2026-12-10T01:30:00Z")));
        when(tenantMembershipService.listTenantMembers(100L, 2002L, 1, 20))
                .thenReturn(new TenantMembersListRespDTO(List.of(member), 1L, 1L, 1, 20));

        mvc.perform(get("/openapi/v1/tenants/2002/members"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].userId").value("301"))
                .andExpect(jsonPath("$.data.items[0].joinedAt").value("2026-12-10T09:30:00+08:00"));

        // #8 PATCH /openapi/v1/tenants/{tenantId}/members/{memberId}/role
        when(tenantMembershipService.updateMemberRole(eq(100L), eq(2002L), eq(301L), any())).thenReturn(Boolean.TRUE);
        mvc.perform(patch("/openapi/v1/tenants/2002/members/301/role")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ADMIN\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value("2002"))
                .andExpect(jsonPath("$.data.memberId").value("301"))
                .andExpect(jsonPath("$.data.role").value("ADMIN"));

        // SUPER_ADMIN rejected with HTTP 400
        mvc.perform(patch("/openapi/v1/tenants/2002/members/301/role")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"SUPER_ADMIN\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("A000001"));

        // Self role update rejected with HTTP 400
        mvc.perform(patch("/openapi/v1/tenants/2002/members/100/role")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"MEMBER\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(TenantErrorCodeEnum.TENANT_MEMBER_UPDATE_ID_SAME.code()));

        // #9 DELETE /openapi/v1/tenants/{tenantId}/members/{memberId}
        when(tenantMembershipService.removeMember(100L, 2002L, 301L)).thenReturn(Boolean.TRUE);
        mvc.perform(delete("/openapi/v1/tenants/2002/members/301"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.removed").value(true))
                .andExpect(jsonPath("$.data.memberId").value("301"));

        // Self removal rejected with HTTP 400
        mvc.perform(delete("/openapi/v1/tenants/2002/members/100"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(TenantErrorCodeEnum.TENANT_MEMBER_REMOVE_ID_SAME.code()));
    }

    @Test
    void inviteAndApprovalEndpoints() throws Exception {
        // #10 GET /openapi/v1/tenants/{tenantId}/invites
        TenantInviteListRespDTO.TenantInviteInfo info = new TenantInviteListRespDTO.TenantInviteInfo()
                .setId(501L)
                .setCode("ABCD1234")
                .setInviteUrl("https://verse.example/join/ABCD1234")
                .setCreatedBy(100L)
                .setCreatedByUsername("alice")
                .setUsageCount(2)
                .setIsActive(1)
                .setCreateTime(Date.from(Instant.parse("2026-12-20T00:00:00Z")));
        when(tenantInviteService.listTenantInviteCodes(100L, 2002L, 1, 20))
                .thenReturn(new TenantInviteListRespDTO().setInviteCodes(List.of(info))
                        .setPage(1).setPageSize(20).setTotal(1L).setTotalPages(1L));
        mvc.perform(get("/openapi/v1/tenants/2002/invites"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].inviteId").value("501"))
                .andExpect(jsonPath("$.data.items[0].active").value(true))
                .andExpect(jsonPath("$.data.items[0].createdAt").value(matchesPattern(ISO_SHANGHAI_PATTERN)));

        // #11 POST /openapi/v1/tenants/{tenantId}/invites (empty body allowed + past expiresAt -> 400)
        TenantInviteRespDTO createdInvite = new TenantInviteRespDTO();
        createdInvite.setInviteId(502L);
        createdInvite.setInviteCode("WXYZ9876");
        createdInvite.setInviteUrl("https://verse.example/join/WXYZ9876");
        when(tenantInviteService.inviteUser(eq(100L), eq(2002L), any())).thenReturn(createdInvite);

        mvc.perform(post("/openapi/v1/tenants/2002/invites"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.inviteId").value("502"))
                .andExpect(jsonPath("$.data.inviteCode").value("WXYZ9876"));

        String futureIso = OffsetDateTime.now(ZoneOffset.ofHours(8)).plusDays(3).toString();
        mvc.perform(post("/openapi/v1/tenants/2002/invites")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expiresAt\":\"" + futureIso + "\"}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/openapi/v1/tenants/2002/invites")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expiresAt\":\"2020-01-01T00:00:00+08:00\"}"))
                .andExpect(status().isBadRequest());

        // #12 & #13 deactivate / activate
        when(tenantInviteService.deactivateInviteCode(100L, 2002L, 502L)).thenReturn(Boolean.TRUE);
        mvc.perform(post("/openapi/v1/tenants/2002/invites/502/deactivate"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inviteId").value("502"))
                .andExpect(jsonPath("$.data.active").value(false));

        when(tenantInviteService.activateInviteCode(100L, 2002L, 502L)).thenReturn(Boolean.TRUE);
        mvc.perform(post("/openapi/v1/tenants/2002/invites/502/activate"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inviteId").value("502"))
                .andExpect(jsonPath("$.data.active").value(true));

        // #14 GET /openapi/v1/tenants/{tenantId}/join-requests
        TenantJoinReqListRespDTO.TenantJoinReqInfo reqInfo = new TenantJoinReqListRespDTO.TenantJoinReqInfo()
                .setRequestId(601L)
                .setUserId(401L)
                .setUsername("carol")
                .setInviteCode("WXYZ9876")
                .setStatus("PENDING")
                .setRequestedAt(Date.from(Instant.parse("2026-12-21T04:00:00Z")));
        TenantJoinReqListRespDTO reqList = new TenantJoinReqListRespDTO();
        reqList.setRequestList(List.of(reqInfo));
        reqList.setPage(1);
        reqList.setPageSize(20);
        reqList.setTotal(1L);
        reqList.setTotalPages(1L);
        when(tenantApprovalService.listJoinRequests(100L, 2002L, 1, 20)).thenReturn(reqList);

        mvc.perform(get("/openapi/v1/tenants/2002/join-requests"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].requestId").value("601"))
                .andExpect(jsonPath("$.data.items[0].userId").value("401"));

        // #15 approve & #16 reject (empty body allowed)
        when(tenantApprovalService.approveJoinRequest(100L, 2002L, 601L)).thenReturn(Boolean.TRUE);
        mvc.perform(post("/openapi/v1/tenants/2002/join-requests/601/approve"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.requestId").value("601"))
                .andExpect(jsonPath("$.data.status").value("APPROVED"));

        when(tenantApprovalService.rejectJoinRequest(eq(100L), eq(2002L), eq(601L), any())).thenReturn(Boolean.TRUE);
        mvc.perform(post("/openapi/v1/tenants/2002/join-requests/601/reject"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.requestId").value("601"))
                .andExpect(jsonPath("$.data.status").value("REJECTED"));

        // Reject with explicit reviewComment JSON payload
        mvc.perform(post("/openapi/v1/tenants/2002/join-requests/601/reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewComment\":\"信息不完整\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("REJECTED"));

        // Invite creation with explicit empty JSON object (expiresAt == null)
        mvc.perform(post("/openapi/v1/tenants/2002/invites")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.inviteId").value("502"));
    }

    @Test
    void governanceSettingsPlanAndActivitiesEndpoints() throws Exception {
        // #17 GET & #18 PUT settings
        TenantSettingsRespDTO settings = new TenantSettingsRespDTO();
        settings.setTenantId(2002L);
        settings.setSettingsVersion("3");
        settings.setType("TEAM");
        settings.setPlanTier("STANDARD");
        settings.setName("Acme");
        settings.setJoinApprovalMode(1);
        settings.setAuditEnabled(true);
        settings.setEffectiveAuditEnabled(true);
        settings.setActivityRecordingEnabled(true);
        settings.setEffectiveActivityRecordingEnabled(true);
        settings.setPlaygroundEnabled(true);
        settings.setRole("ADMIN");
        settings.setEditable(true);

        when(tenantSettingsService.getSettings(100L, 2002L)).thenReturn(settings);
        mvc.perform(get("/openapi/v1/tenants/2002/settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value("2002"))
                .andExpect(jsonPath("$.data.auditEnabled").value(true));

        when(tenantSettingsService.updateSettings(eq(100L), eq(2002L), any())).thenReturn(settings);
        mvc.perform(put("/openapi/v1/tenants/2002/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Acme\",\"joinApprovalMode\":1,\"auditEnabled\":true,\"activityRecordingEnabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.settingsVersion").value("3"));

        // #19 GET /openapi/v1/tenants/{tenantId}/plan
        TenantPlanRespDTO plan = new TenantPlanRespDTO();
        plan.setTenantId("2002");
        plan.setPlanTier("STANDARD");
        plan.setPlanUpdatedAt("2026-12-01T00:00:00Z");
        when(tenantPlanQueryService.getTenantPlan(100L, 2002L)).thenReturn(plan);
        mvc.perform(get("/openapi/v1/tenants/2002/plan"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value("2002"))
                .andExpect(jsonPath("$.data.planUpdatedAt").value("2026-12-01T08:00:00+08:00"));

        // #20 GET /openapi/v1/tenants/{tenantId}/activities
        TenantActivityItemRespDTO act = new TenantActivityItemRespDTO();
        act.setEventId("evt-1");
        act.setCategory("MEMBER");
        act.setActivityType("MEMBER_JOINED");
        act.setActorUserId(100L);
        act.setOccurredAt(LocalDateTime.of(2026, 12, 25, 11, 30, 0));
        TenantActivityListRespDTO page = new TenantActivityListRespDTO();
        page.setItems(List.of(act));
        page.setNextCursor("cur-2");
        page.setHasMore(Boolean.TRUE);
        when(tenantActivityQueryService.listActivities(100L, 2002L, 20, null)).thenReturn(page);

        mvc.perform(get("/openapi/v1/tenants/2002/activities").param("limit", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].eventId").value("evt-1"))
                .andExpect(jsonPath("$.data.items[0].actorUserId").value("100"))
                .andExpect(jsonPath("$.data.items[0].occurredAt").value("2026-12-25T11:30:00+08:00"))
                .andExpect(jsonPath("$.data.nextCursor").value("cur-2"))
                .andExpect(jsonPath("$.data.hasMore").value(true));
    }

    @Test
    void realHttpStatusMappingAndAntiEnumerationMasking() throws Exception {
        when(tenantCrudService.getTenantInfo(100L, 9001L))
                .thenThrow(new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST));
        when(tenantCrudService.getTenantInfo(100L, 9002L))
                .thenThrow(new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED));

        mvc.perform(get("/openapi/v1/tenants/9001"))
                .andExpect(status().isNotFound())
                .andExpect(header().exists(OpenApiRequestIds.HEADER_NAME))
                .andExpect(jsonPath("$.code").value("B000300"))
                .andExpect(jsonPath("$.message").value("目标租户不存在或无权访问"))
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        mvc.perform(get("/openapi/v1/tenants/9002"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("B000300"))
                .andExpect(jsonPath("$.message").value("目标租户不存在或无权访问"));

        when(tenantInviteService.listTenantInviteCodes(100L, 2002L, 1, 20))
                .thenThrow(new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED));
        mvc.perform(get("/openapi/v1/tenants/2002/invites"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code()));

        when(tenantApprovalService.approveJoinRequest(100L, 2002L, 601L))
                .thenThrow(new ClientException(TenantErrorCodeEnum.REQUEST_HAS_BEEN_REVIEWED));
        mvc.perform(post("/openapi/v1/tenants/2002/join-requests/601/approve"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(TenantErrorCodeEnum.REQUEST_HAS_BEEN_REVIEWED.code()));

        when(tenantInviteService.inviteUser(eq(100L), eq(2002L), any()))
                .thenThrow(new ClientException(TenantErrorCodeEnum.INVITE_CODE_GENE_PER_DAY_LIMIT));
        mvc.perform(post("/openapi/v1/tenants/2002/invites"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(TenantErrorCodeEnum.INVITE_CODE_GENE_PER_DAY_LIMIT.code()));
    }

    @Test
    void everyOpenApiControllerMustCarryOpenApiEndpointAnnotation() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));

        int matched = 0;
        for (var candidate : scanner.findCandidateComponents("com.yonagi.verse.modules")) {
            Class<?> controllerClass = Class.forName(candidate.getBeanClassName());
            RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(controllerClass, RequestMapping.class);
            if (mapping == null) {
                continue;
            }
            for (String path : mapping.value()) {
                if (path != null && path.startsWith("/openapi")) {
                    matched++;
                    assertTrue(
                            AnnotatedElementUtils.hasAnnotation(controllerClass, OpenApiEndpoint.class),
                            "OpenAPI controller missing @OpenApiEndpoint: " + controllerClass.getName());
                }
            }
        }
        assertTrue(matched >= 9, "Expected at least 9 OpenAPI controllers, found " + matched);
    }

    private TenantInfoRespDTO detail(Long id, String name, String desc, int auditEnabled) {
        TenantInfoRespDTO resp = new TenantInfoRespDTO();
        resp.setTenantId(id);
        resp.setName(name);
        resp.setType("TEAM");
        resp.setPlanTier("FREE");
        resp.setDescription(desc);
        resp.setRole("SUPER_ADMIN");
        resp.setMemberCount(1L);
        resp.setAuditEnabled(auditEnabled);
        return resp;
    }
}
