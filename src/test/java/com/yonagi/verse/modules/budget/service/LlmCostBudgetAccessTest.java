package com.yonagi.verse.modules.budget.service;
import com.yonagi.verse.modules.budget.infra.mapper.LlmCostBudgetMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import com.yonagi.verse.common.util.BudgetPeriodResolver;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.llm.service.PricingConfigurationService;
import com.yonagi.verse.modules.tenant.service.TenantAccessPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LlmCostBudgetAccessTest {
    private final TenantMapper tenants = mock(TenantMapper.class);
    private final UserMapper users = mock(UserMapper.class);
    private final LlmCostBudgetMapper budgets = mock(LlmCostBudgetMapper.class);
    private final LlmServiceMapper services = mock(LlmServiceMapper.class);
    private final LlmCostBudgetLedger ledger = mock(LlmCostBudgetLedger.class);
    private final TenantAccessPolicy access = new TenantAccessPolicy(tenants, mock(UserTenantMapper.class));
    private final LlmCostBudgetConfigurationService service = new LlmCostBudgetConfigurationService(
            budgets, new com.yonagi.verse.modules.llm.infra.adapter.LlmModelReadAdapter(services, null, null),
            mock(PricingConfigurationService.class), access, ledger,
            mock(BudgetPeriodResolver.class), new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(users));

    @BeforeEach
    void activeTenantAndUser() {
        when(tenants.selectActiveTenantForShare(2L)).thenReturn(new TenantDO());
        when(users.selectActiveUserForShare(1L)).thenReturn(new UserDO());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MEMBER", "ADMIN", "SUPER_ADMIN"})
    void permissionsCoordinateTenantBeforeUserAndMembership(String role) {
        when(budgets.role(2L, 1L)).thenReturn(role);

        assertEquals(role, service.requireMember(2L, 1L));

        var order = inOrder(tenants, users, budgets);
        order.verify(tenants).selectActiveTenantForShare(2L);
        order.verify(users).selectActiveUserForShare(1L);
        order.verify(budgets).role(2L, 1L);
        verifyNoInteractions(services, ledger);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "SUPER_ADMIN"})
    void administratorsRetainWritePermission(String role) {
        when(budgets.role(2L, 1L)).thenReturn(role);
        service.requireAdmin(2L, 1L);
        verify(budgets).role(2L, 1L);
    }

    @Test
    void membersCannotEnterBudgetWriteFlow() {
        when(budgets.role(2L, 1L)).thenReturn("MEMBER");
        var failure = assertThrows(ClientException.class, () -> service.update(1L, 2L, 10L, null));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), failure.getErrorCode());
        verifyNoInteractions(services, ledger);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"OWNER", "LEFT"})
    void missingOrInvalidMembershipCannotReadBudgets(String role) {
        when(budgets.role(2L, 1L)).thenReturn(role);
        var failure = assertThrows(ClientException.class, () -> service.status(1L, 2L, 10L));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), failure.getErrorCode());
        verifyNoInteractions(services, ledger);
    }

    @Test
    void inactiveAccountIsDeniedBeforeMembershipOrLedgerReads() {
        when(users.selectActiveUserForShare(1L)).thenReturn(null);
        var failure = assertThrows(ClientException.class, () -> service.status(1L, 2L, 10L));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), failure.getErrorCode());
        verifyNoInteractions(budgets, services, ledger);
    }

    @Test
    void inactiveTenantIsDeniedBeforeUserLock() {
        when(tenants.selectActiveTenantForShare(2L)).thenReturn(null);
        var failure = assertThrows(ClientException.class, () -> service.status(1L, 2L, 10L));
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_EXIST.code(), failure.getErrorCode());
        verifyNoInteractions(users, budgets, services, ledger);
    }

    @Test
    void nullTenantRetainsItsValidationError() {
        var failure = assertThrows(ClientException.class, () -> service.requireMember(null, 1L));
        assertEquals(TenantErrorCodeEnum.TENANT_ID_IS_NULL.code(), failure.getErrorCode());
        verifyNoInteractions(tenants, users, budgets, services, ledger);
    }

    @Test
    void userLockFailurePropagatesWithoutContinuingAuthorization() {
        var failure = new DataAccessResourceFailureException("database unavailable");
        when(users.selectActiveUserForShare(1L)).thenThrow(failure);
        assertSame(failure, assertThrows(DataAccessResourceFailureException.class,
                () -> service.status(1L, 2L, 10L)));
        verifyNoInteractions(budgets, services, ledger);
    }

    @Test
    void membershipFailureDoesNotBecomeAnEmptyBudgetStatus() {
        var failure = new DataAccessResourceFailureException("membership unavailable");
        when(budgets.role(2L, 1L)).thenThrow(failure);
        assertSame(failure, assertThrows(DataAccessResourceFailureException.class,
                () -> service.status(1L, 2L, 10L)));
        verifyNoInteractions(services, ledger);
    }

    @Test
    void warningPlanDeltaBlocksUnsupportedTiersAndChannelsWhilePreservingLegacyConfig() throws Exception {
        var dbConfig = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(dbConfig, "llm-budget-plan"), TenantDO.class);

        when(budgets.role(2L, 1L)).thenReturn("ADMIN");
        when(services.lockByServiceId(2L, 10L)).thenReturn(10L);

        var row = new com.yonagi.verse.modules.budget.infra.entity.LlmCostBudgetDO();
        row.setId(1L);
        row.setTenantId(2L);
        row.setServiceId(10L);
        row.setConfigVersion(1L);
        row.setCostLimitEnabled(true);
        row.setDailyLimitFen(new java.math.BigDecimal("100"));
        row.setWarningEnabled(false);
        row.setWarningThresholdPercent(80);
        row.setWarningChannels("[]");
        when(ledger.lock(2L, 10L)).thenReturn(row);

        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        // 1. FREE 租户启用模型成本预警被拒绝
        TenantDO freeTenant = new TenantDO();
        freeTenant.setTenantId(2L);
        freeTenant.setType("TEAM");
        freeTenant.setPlanTier("FREE");
        freeTenant.setStatus(1);
        freeTenant.setDelFlag(0);
        when(tenants.selectOne(any())).thenReturn(freeTenant);

        var enableWarn = mapper.readValue(
                "{\"costLimit\":{\"expectedVersion\":\"1\"},\"costWarning\":{\"enabled\":true,\"thresholdPercent\":80,\"channels\":[\"EMAIL\"]}}",
                com.yonagi.verse.modules.budget.web.dto.LlmCostBudgetUpdateReqDTO.class);

        ClientException freeEx = assertThrows(ClientException.class, () -> service.update(1L, 2L, 10L, enableWarn));
        assertEquals(com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(),
                freeEx.getErrorCode());

        // 2. FREE 租户保留存量已启用的 IN_APP 渠道时，新增 EMAIL 仍被拒绝，保留原渠道则通过套餐差量门控
        row.setWarningEnabled(true);
        row.setWarningChannels("[\"IN_APP\"]");
        var addEmail = mapper.readValue(
                "{\"costLimit\":{\"expectedVersion\":\"1\"},\"costWarning\":{\"enabled\":true,\"thresholdPercent\":85,\"channels\":[\"IN_APP\",\"EMAIL\"]}}",
                com.yonagi.verse.modules.budget.web.dto.LlmCostBudgetUpdateReqDTO.class);
        ClientException emailEx = assertThrows(ClientException.class, () -> service.update(1L, 2L, 10L, addEmail));
        assertEquals(com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(),
                emailEx.getErrorCode());

        row.setWarningEnabled(true);
        row.setWarningChannels("[\"IN_APP\"]");
        var keepLegacy = mapper.readValue(
                "{\"costLimit\":{\"expectedVersion\":\"1\"},\"costWarning\":{\"enabled\":true,\"thresholdPercent\":90,\"channels\":[\"IN_APP\"]}}",
                com.yonagi.verse.modules.budget.web.dto.LlmCostBudgetUpdateReqDTO.class);
        ClientException afterPlanGate = assertThrows(ClientException.class, () -> service.update(1L, 2L, 10L, keepLegacy));
        assertEquals(com.yonagi.verse.modules.apikey.api.CostBudgetErrorCodeEnum.LLM_PRICE_REQUIRED.code(),
                afterPlanGate.getErrorCode());

        // 3. STANDARD 租户新增 SMS 渠道被拒绝
        TenantDO stdTenant = new TenantDO();
        stdTenant.setTenantId(2L);
        stdTenant.setType("TEAM");
        stdTenant.setPlanTier("STANDARD");
        stdTenant.setStatus(1);
        stdTenant.setDelFlag(0);
        when(tenants.selectOne(any())).thenReturn(stdTenant);
        row.setWarningEnabled(false);
        row.setWarningChannels("[]");
        var smsWarn = mapper.readValue(
                "{\"costLimit\":{\"expectedVersion\":\"1\"},\"costWarning\":{\"enabled\":true,\"thresholdPercent\":80,\"channels\":[\"SMS\"]}}",
                com.yonagi.verse.modules.budget.web.dto.LlmCostBudgetUpdateReqDTO.class);
        ClientException smsEx = assertThrows(ClientException.class, () -> service.update(1L, 2L, 10L, smsWarn));
        assertEquals(com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(),
                smsEx.getErrorCode());
    }
}
