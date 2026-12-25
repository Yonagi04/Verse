package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.common.security.JwtUtil;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantBudgetInitializer;
import com.yonagi.verse.modules.tenant.api.TenantNotificationPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanCheckoutCapabilityPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanSubscriptionReadPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.api.TenantPlanUpgradeAuthorizationPort;
import com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator;
import com.yonagi.verse.modules.tenant.api.TenantSubscriptionLifecyclePort;
import com.yonagi.verse.modules.tenant.infra.config.TenantPlanProperties;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import com.yonagi.verse.modules.tenant.web.dto.TenantActivityDetailRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantCloseReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantMemberRoleUpdateReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantPlanUpgradeReqDTO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证租户模块自动续费查询视图、订阅生命周期同步回调与动态详情读取契约。
 */
class TenantAutoRenewLifecycleHooksTest {

    @Test
    void planQueryServiceReflectsAutoRenewActivePlanGraceUntilAndDisablesManualRenew() {
        TenantAccessPolicy access = mock(TenantAccessPolicy.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        TenantPlanProperties props = new TenantPlanProperties();
        TenantPlanCheckoutCapabilityPort checkoutPort = () -> true;
        TenantPlanSubscriptionReadPort inactiveReader = mock(TenantPlanSubscriptionReadPort.class);
        TenantPlanSubscriptionReadPort activeReader = mock(TenantPlanSubscriptionReadPort.class);
        when(inactiveReader.hasActiveAutoRenewal(100L)).thenReturn(false);
        when(activeReader.hasActiveAutoRenewal(100L)).thenReturn(true);
        when(activeReader.hasActiveAutoRenewal(101L)).thenReturn(false);

        TenantPlanQueryService querySvc = new TenantPlanQueryService(
                access, userTenantService, List.of(), props, List.of(checkoutPort),
                Arrays.asList(null, inactiveReader, activeReader));
        TenantPlanQueryService nullReadersSvc = new TenantPlanQueryService(
                access, userTenantService, null, props, null, null);

        TenantDO activeSubTenant = teamTenant(100L, "STANDARD");
        activeSubTenant.setPlanExpireAt(LocalDateTime.of(2026, 6, 1, 0, 0));
        activeSubTenant.setPlanGraceUntil(LocalDateTime.of(2026, 6, 4, 0, 0));

        TenantPlanRespDTO withAutoRenew = querySvc.assemble(activeSubTenant, "ADMIN", 10L);
        assertTrue(withAutoRenew.getAutoRenewActive());
        assertFalse(withAutoRenew.getCanRenew());
        assertNotNull(withAutoRenew.getPlanGraceUntil());

        TenantDO noAutoRenewTenant = teamTenant(101L, "STANDARD");
        TenantPlanRespDTO withoutAutoRenew = querySvc.assemble(noAutoRenewTenant, "ADMIN", 10L);
        assertFalse(withoutAutoRenew.getAutoRenewActive());
        assertTrue(withoutAutoRenew.getCanRenew());

        // 个人租户与 null readers 列表兜底
        TenantDO personal = teamTenant(102L, "FREE");
        personal.setType("PERSONAL");
        TenantPlanRespDTO personalResp = nullReadersSvc.assemble(personal, "SUPER_ADMIN", 10L);
        assertFalse(personalResp.getAutoRenewActive());
        assertFalse(personalResp.getCanRenew());
    }

    @Test
    void membershipServiceNotifiesLifecycleListenersOnLeaveDemoteAndRemove() {
        TenantAccessPolicy access = mock(TenantAccessPolicy.class);
        UserTenantService userTenantService = mock(UserTenantService.class);
        UserDirectoryPort userDir = mock(UserDirectoryPort.class);
        TenantMapper tenantMapper = mock(TenantMapper.class);
        TenantValidationHelper helper = mock(TenantValidationHelper.class);
        TenantNotificationPort notification = mock(TenantNotificationPort.class);
        TenantInviteService inviteService = mock(TenantInviteService.class);
        TenantApprovalService approvalService = mock(TenantApprovalService.class);
        CurrentTenantStateService stateService = mock(CurrentTenantStateService.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        TenantActivityRecorder recorder = mock(TenantActivityRecorder.class);
        TenantSubscriptionLifecyclePort listener = mock(TenantSubscriptionLifecyclePort.class);

        TenantMembershipService svc = new TenantMembershipService(
                access, userTenantService, userDir, tenantMapper, helper, notification,
                inviteService, approvalService, stateService, redis, recorder, List.of(listener));
        // 覆盖 null 监听器兜底构造器分支
        assertNotNull(new TenantMembershipService(
                access, userTenantService, userDir, tenantMapper, helper, notification,
                inviteService, approvalService, stateService, redis, recorder, null));

        TenantDO team = teamTenant(200L, "STANDARD");
        when(access.activeTenant(200L)).thenReturn(team);
        when(helper.validateTenantTeamActive(eq(200L), any())).thenReturn(team);
        when(tenantMapper.selectActiveTenantForUpdate(200L)).thenReturn(team);
        when(userTenantService.isUserJoinedTenant(anyLong(), eq(200L))).thenReturn(true);
        when(userDir.findUser(anyLong())).thenReturn(Optional.empty());
        when(stateService.removeMembershipAndFallback(anyLong(), eq(200L))).thenReturn(1L);

        // 1. 管理员主动退出租户 -> SUBSCRIBER_LEFT
        when(userTenantService.getRoleByUserIdAndTenantId(20L, 200L)).thenReturn("ADMIN");
        svc.leaveTenant(20L, 200L);
        verify(listener).onSubscriberAccessRevokedInTx(200L, 20L, "SUBSCRIBER_LEFT");

        // 2. 超级管理员将 ADMIN 降级为 MEMBER -> SUBSCRIBER_DEMOTED
        when(userTenantService.getRoleByUserIdAndTenantId(10L, 200L)).thenReturn("SUPER_ADMIN");
        when(userTenantService.getRoleByUserIdAndTenantId(21L, 200L)).thenReturn("ADMIN");
        TenantMemberRoleUpdateReqDTO req = new TenantMemberRoleUpdateReqDTO();
        req.setNewRole("MEMBER");
        svc.updateMemberRole(10L, 200L, 21L, req);
        verify(listener).onSubscriberAccessRevokedInTx(200L, 21L, "SUBSCRIBER_DEMOTED");

        // 3. 移出成员 -> SUBSCRIBER_REMOVED
        svc.removeMember(10L, 200L, 21L);
        verify(listener).onSubscriberAccessRevokedInTx(200L, 21L, "SUBSCRIBER_REMOVED");
    }

    @Test
    void upgradeAndCloseTenantNotifySubscriptionLifecycleListenersAndDetailsReaderParsesFields() {
        // 1. TenantPlanUpgradeService 回调 onPlanDirectlyUpgradedInTx
        TenantMapper tenantMapper = mock(TenantMapper.class);
        UserTenantMapper userTenantMapper = mock(UserTenantMapper.class);
        TenantPlanUpgradeAuthorizationPort auth = mock(TenantPlanUpgradeAuthorizationPort.class);
        TenantActivityRecorder recorder = mock(TenantActivityRecorder.class);
        TenantPlanQueryService queryService = mock(TenantPlanQueryService.class);
        TenantRateLimitInvalidator rateLimit = mock(TenantRateLimitInvalidator.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        TenantSubscriptionLifecyclePort listener = mock(TenantSubscriptionLifecyclePort.class);

        TenantPlanUpgradeService upgradeSvc = new TenantPlanUpgradeService(
                tenantMapper, userTenantMapper, auth, recorder, queryService, rateLimit, redis,
                new SimpleMeterRegistry(), List.of(listener));
        assertNotNull(new TenantPlanUpgradeService(
                tenantMapper, userTenantMapper, auth, recorder, queryService, rateLimit, redis,
                new SimpleMeterRegistry(), null));

        TenantDO team = teamTenant(300L, "FREE");
        team.setPlanVersion(0L);
        UserTenantDO membership = new UserTenantDO();
        membership.setUserId(10L);
        membership.setTenantId(300L);
        membership.setRole("SUPER_ADMIN");

        when(tenantMapper.selectActiveTenantForUpdate(300L)).thenReturn(team);
        when(userTenantMapper.lockActiveJoiningUser(10L)).thenReturn(10L);
        when(userTenantMapper.selectActiveMembershipForUpdate(10L, 300L)).thenReturn(membership);
        when(tenantMapper.upgradePlan(eq(300L), eq(0L), eq(1L), eq("STANDARD"), any())).thenReturn(1);
        when(queryService.assemble(any(), eq("SUPER_ADMIN"), eq(10L))).thenReturn(new TenantPlanRespDTO());

        TenantPlanUpgradeReqDTO upReq = new TenantPlanUpgradeReqDTO();
        upReq.setTargetPlan("STANDARD");
        upReq.setBillingCycle("MONTHLY");
        upReq.setExpectedPlanVersion("0");
        upgradeSvc.upgradePlan(10L, 300L, upReq);
        verify(listener).onPlanDirectlyUpgradedInTx(300L, TenantPlanTier.STANDARD);

        // 2. TenantCrudService.closeTenant 回调 onTenantClosedInTx
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenReturn("tok-close");
        JwtUtil jwtUtil = mock(JwtUtil.class);
        when(jwtUtil.validateToken("tok-close")).thenReturn(true);
        TenantValidationHelper helper = mock(TenantValidationHelper.class);
        when(helper.validateTenantTeamActive(eq(300L), any())).thenReturn(team);
        CurrentTenantStateService stateService = mock(CurrentTenantStateService.class);
        when(stateService.closeTenantAndFallback(10L, 300L)).thenReturn(team);
        UserTenantService userTenantService = mock(UserTenantService.class);
        when(userTenantService.listActiveMembers(300L)).thenReturn(List.of(membership));

        TenantCrudService crudSvc = new TenantCrudService(
                mock(TenantAccessPolicy.class), tenantMapper, mock(TenantBudgetInitializer.class),
                userTenantService, mock(UserDirectoryPort.class), redis, jwtUtil,
                mock(TenantNotificationPort.class), helper, mock(TenantMediaService.class),
                stateService, recorder, List.of(listener));
        assertNotNull(new TenantCrudService(
                mock(TenantAccessPolicy.class), tenantMapper, mock(TenantBudgetInitializer.class),
                userTenantService, mock(UserDirectoryPort.class), redis, jwtUtil,
                mock(TenantNotificationPort.class), helper, mock(TenantMediaService.class),
                stateService, recorder, null));

        TenantCloseReqDTO closeReq = new TenantCloseReqDTO();
        closeReq.setDisableToken("tok-close");
        closeReq.setConfirmText("Team300");
        assertTrue(crudSvc.closeTenant(10L, 300L, closeReq));
        verify(listener).onTenantClosedInTx(300L);

        // 3. TenantActivityDetailsReader 读取 subscriptionNo 与 reason
        TenantActivityDetailRespDTO detail = TenantActivityDetailsReader.read(
                TenantActivityType.TENANT_AUTO_RENEW_DISABLED.name(),
                "{\"plan\":\"STANDARD\",\"provider\":\"STRIPE\","
                        + "\"subscriptionNo\":\"BS_900\",\"reason\":\"USER_CANCEL\"}");
        assertEquals("BS_900", detail.getSubscriptionNo());
        assertEquals("USER_CANCEL", detail.getReason());
    }

    private static TenantDO teamTenant(Long id, String tier) {
        TenantDO t = new TenantDO();
        t.setTenantId(id);
        t.setName("Team" + id);
        t.setType("TEAM");
        t.setStatus(1);
        t.setDelFlag(0);
        t.setPlanTier(tier);
        t.setPlanVersion(1L);
        return t;
    }
}
