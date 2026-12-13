package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.common.async.api.ReliableDomainEventPublisher;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.messaging.SendRecordStore;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.util.BudgetPeriodResolver;
import com.yonagi.verse.modules.apikey.api.ApiKeyLookupPort;
import com.yonagi.verse.modules.budget.infra.entity.CostBudgetPeriodDO;
import com.yonagi.verse.modules.budget.infra.entity.LlmCostAlertDeliveryDO;
import com.yonagi.verse.modules.budget.infra.entity.LlmCostAlertEventDO;
import com.yonagi.verse.modules.budget.infra.entity.LlmCostBudgetDO;
import com.yonagi.verse.modules.budget.infra.entity.TenantCostBudgetDO;
import com.yonagi.verse.modules.budget.infra.mapper.LlmCostAlertDeliveryMapper;
import com.yonagi.verse.modules.budget.infra.mapper.LlmCostAlertEventMapper;
import com.yonagi.verse.modules.budget.infra.projection.CostAlertRecipient;
import com.yonagi.verse.modules.budget.infra.projection.TenantAlertSnapshot;
import com.yonagi.verse.modules.budget.service.CostAlertDeliveryGuard;
import com.yonagi.verse.modules.budget.service.LlmCostAlertCaptureService;
import com.yonagi.verse.modules.budget.service.LlmCostBudgetLedger;
import com.yonagi.verse.modules.budget.service.TenantCostBudgetLedger;
import com.yonagi.verse.modules.budget.service.TenantPlanBudgetPolicy;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.llm.api.LlmModelReadPort;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.service.InFlightRequestCoalescer;
import com.yonagi.verse.modules.llm.service.LlmAuditAccessPolicy;
import com.yonagi.verse.modules.llm.service.LlmForwardGuard;
import com.yonagi.verse.modules.llm.web.LlmForwardController;
import com.yonagi.verse.modules.playground.service.PlaygroundConfiguration;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.ConfigDTO;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.LaneDTO;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.RunConfigDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.usage.api.UsageExportType;
import com.yonagi.verse.modules.usage.api.UsageGranularity;
import com.yonagi.verse.modules.usage.api.UsageModelCatalogPort;
import com.yonagi.verse.modules.usage.infra.config.UsageReportingProperties;
import com.yonagi.verse.modules.usage.service.UsageReportAccessPolicy;
import com.yonagi.verse.modules.usage.service.UsageReportFilter;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TenantPlanCrossModuleEnforcementTest {

    @Test
    void llmForwardGuardCapsRpmTpmAndDisablesModelLimitOnFree() {
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
        LlmForwardGuard guard = new LlmForwardGuard(tenantAccess, mock(AesUtil.class), mock(RateLimiter.class));
        TenantSnapshot downgradedFree = new TenantSnapshot(
                20L, "team", "TEAM", TenantPlanTier.FREE, 1L, 1L, 1, 2000, 5_000_000, 1, 1, 1);
        LlmServiceDO service = new LlmServiceDO();
        service.setServiceId(30L);
        service.setRateLimitRpm(500);
        service.setRateLimitTpm(900_000);
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(20L).setApiKeyId(40L)
                .setApiKeyRateLimitRpm(300).setApiKeyRateLimitTpm(500_000);

        RateLimitContext rateCtx = guard.buildRateContext(ctx, downgradedFree, service);

        assertEquals(60, rateCtx.getTenantRpm());
        assertEquals(100_000, rateCtx.getTenantTpm());
        assertEquals(60, rateCtx.getApiKeyRpm());
        assertEquals(100_000, rateCtx.getApiKeyTpm());
        assertNull(rateCtx.getModelRpm());
        assertNull(rateCtx.getModelTpm());
    }

    @Test
    void budgetPolicyFiltersPeriodsAndChannelsByPlan() {
        TenantAccessPort access = mock(TenantAccessPort.class);
        TenantPlanBudgetPolicy policy = new TenantPlanBudgetPolicy(access);
        TenantCostBudgetDO config = new TenantCostBudgetDO();
        config.setTenantId(20L);
        config.setCostLimitEnabled(true);
        config.setDailyLimitFen(BigDecimal.valueOf(100));
        config.setWeeklyLimitFen(BigDecimal.valueOf(500));
        config.setMonthlyLimitFen(BigDecimal.valueOf(2000));

        when(access.requireActiveTenant(20L)).thenReturn(snapshot(TenantPlanTier.FREE));
        assertFalse(policy.isTenantBudgetEffective(config));
        assertNull(policy.effectiveTenantLimit(config, "MONTH"));
        assertEquals(List.of("IN_APP"), policy.filterAlertChannels(20L, List.of("IN_APP", "EMAIL", "SMS")));

        when(access.requireActiveTenant(20L)).thenReturn(snapshot(TenantPlanTier.STANDARD));
        assertTrue(policy.isTenantBudgetEffective(config));
        assertNull(policy.effectiveTenantLimit(config, "DAY"));
        assertNull(policy.effectiveTenantLimit(config, "WEEK"));
        assertEquals(BigDecimal.valueOf(2000), policy.effectiveTenantLimit(config, "MONTH"));
        assertEquals(List.of("IN_APP", "EMAIL"), policy.filterAlertChannels(20L, List.of("IN_APP", "EMAIL", "SMS")));

        when(access.requireActiveTenant(20L)).thenReturn(snapshot(TenantPlanTier.PREMIUM));
        assertEquals(BigDecimal.valueOf(100), policy.effectiveTenantLimit(config, "DAY"));
        assertEquals(List.of("IN_APP", "EMAIL", "SMS"), policy.filterAlertChannels(20L, List.of("IN_APP", "EMAIL", "SMS")));
    }

    @Test
    void downgradedFreeBlocksViewingAuditAndActivities() {
        TenantAccessPort accessPort = mock(TenantAccessPort.class);
        UserContext ctx = new UserContext().setUserId(1L).setCurrentTenantId(20L).setRole("SUPER_ADMIN");
        when(accessPort.requireContext(ctx, 20L)).thenReturn(snapshot(TenantPlanTier.FREE));
        LlmAuditAccessPolicy auditAccess = new LlmAuditAccessPolicy(accessPort);

        ClientException auditEx = assertThrows(ClientException.class,
                () -> auditAccess.requireAuditReadable(ctx, 20L));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), auditEx.getErrorCode());

        TenantAccessPolicy tenantAccess = mock(TenantAccessPolicy.class);
        TenantDO downgraded = new TenantDO();
        downgraded.setTenantId(20L);
        downgraded.setType("TEAM");
        downgraded.setPlanTier("FREE");
        downgraded.setActivityRecordingEnabled(1);
        when(tenantAccess.requireMemberEntity(1L, 20L)).thenReturn(downgraded);
        TenantActivityAccessPolicy activityAccess = new TenantActivityAccessPolicy(tenantAccess);

        ClientException activityEx = assertThrows(ClientException.class,
                () -> activityAccess.requireRecording(1L, 20L));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), activityEx.getErrorCode());
    }

    @Test
    void usagePolicyAllowsDashboardOnFreeWhileBlockingCustomHourHistoricalSliceAndExport() {
        TenantMembershipPort membership = mock(TenantMembershipPort.class);
        TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
        when(membership.isUserJoinedTenant(1L, 20L)).thenReturn(true);
        when(membership.getRoleByUserIdAndTenantId(1L, 20L)).thenReturn("ADMIN");
        when(tenantAccess.requireActiveTenant(20L)).thenReturn(snapshot(TenantPlanTier.FREE));

        UsageReportAccessPolicy policy = new UsageReportAccessPolicy(
                membership, new UsageReportingProperties(),
                mock(ApiKeyLookupPort.class), mock(UsageModelCatalogPort.class), tenantAccess);
        UserContext ctx = new UserContext().setUserId(1L).setRole("ADMIN");

        // 工作台固定 24 小时视图放行
        assertDoesNotThrow(() -> policy.resolveDashboardFilter(ctx, 20L, UsageGranularity.HOUR,
                LocalDateTime.now().minusHours(24), LocalDateTime.now()));

        // 自定义按小时查询拦截
        ClientException hourEx = assertThrows(ClientException.class,
                () -> policy.resolveFilter(ctx, 20L, UsageGranularity.HOUR, null, null, null, null, null));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_USAGE_WINDOW_EXCEEDED.code(), hourEx.getErrorCode());

        // 超过 7 天（7 天 1 小时，防止 Duration.toDays 截断放行）必须拦截
        LocalDateTime exactNow = LocalDateTime.now();
        ClientException fractionalEx = assertThrows(ClientException.class,
                () -> policy.resolveFilter(ctx, 20L, UsageGranularity.DAY,
                        exactNow.minusDays(7), exactNow.plusHours(1), null, null, null));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_USAGE_WINDOW_EXCEEDED.code(), fractionalEx.getErrorCode());

        // 历史超窗切片拦截
        ClientException histEx = assertThrows(ClientException.class,
                () -> policy.resolveFilter(ctx, 20L, UsageGranularity.DAY,
                        LocalDateTime.now().minusDays(40), LocalDateTime.now().minusDays(37), null, null, null));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_USAGE_WINDOW_EXCEEDED.code(), histEx.getErrorCode());

        // 免费版禁止导出；标准版禁止 RAW 导出，且省略 from/to 的 MONTH 查询自动收敛到 90 天窗口内
        ClientException freeExport = assertThrows(ClientException.class,
                () -> policy.resolveExportFilter(ctx, 20L, UsageGranularity.DAY, null, null,
                        null, null, null, UsageExportType.TIMESERIES));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_EXPORT_NOT_ALLOWED.code(), freeExport.getErrorCode());

        when(tenantAccess.requireActiveTenant(20L)).thenReturn(snapshot(TenantPlanTier.STANDARD));
        UsageReportFilter monthFilter = assertDoesNotThrow(() -> policy.resolveFilter(
                ctx, 20L, UsageGranularity.MONTH, null, null, null, null, null));
        assertTrue(Duration.between(monthFilter.from(), monthFilter.to()).compareTo(Duration.ofDays(90)) <= 0);
        ClientException stdRaw = assertThrows(ClientException.class,
                () -> policy.resolveExportFilter(ctx, 20L, UsageGranularity.DAY, null, null,
                        null, null, null, UsageExportType.RAW));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_EXPORT_NOT_ALLOWED.code(), stdRaw.getErrorCode());
    }

    @Test
    void mandatoryPlanConstructorsFailClosedWhenNullInjected() {
        assertThrows(NullPointerException.class, () -> new UsageReportAccessPolicy(
                mock(TenantMembershipPort.class), new UsageReportingProperties(),
                mock(ApiKeyLookupPort.class), mock(UsageModelCatalogPort.class), null));
        assertThrows(NullPointerException.class, () -> new LlmForwardController(
                mock(com.yonagi.verse.modules.llm.api.LlmForwardService.class),
                new InFlightRequestCoalescer(), null));
        assertThrows(NullPointerException.class, () -> new LlmCostAlertCaptureService(
                mock(LlmCostAlertEventMapper.class), mock(LlmCostAlertDeliveryMapper.class),
                mock(LlmModelReadPort.class), mock(ReliableDomainEventPublisher.class),
                new BudgetPeriodResolver(Clock.systemUTC()), null));
        assertThrows(NullPointerException.class, () -> new CostAlertDeliveryGuard(
                mock(LlmCostBudgetLedger.class), mock(TenantCostBudgetLedger.class),
                mock(TenantMembershipPort.class), mock(LlmCostAlertEventMapper.class),
                mock(LlmCostAlertDeliveryMapper.class), mock(UserDirectoryPort.class),
                mock(SendRecordStore.class), new BudgetPeriodResolver(Clock.systemUTC()), null));
    }

    @Test
    void costAlertCaptureAndDeliveryGuardEnforceThresholdWarningPlanAndSkipEmptyChannelGhostEvents() {
        var dbConfig = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(dbConfig, "plan-alert-test"),
                LlmCostAlertEventDO.class);

        TenantAccessPort access = mock(TenantAccessPort.class);
        TenantPlanBudgetPolicy planPolicy = new TenantPlanBudgetPolicy(access);
        LlmCostAlertEventMapper events = mock(LlmCostAlertEventMapper.class);
        LlmCostAlertDeliveryMapper deliveries = mock(LlmCostAlertDeliveryMapper.class);
        LlmModelReadPort services = mock(LlmModelReadPort.class);
        ReliableDomainEventPublisher publisher = mock(ReliableDomainEventPublisher.class);
        BudgetPeriodResolver time = new BudgetPeriodResolver(Clock.fixed(Instant.parse("2026-10-17T07:00:00Z"), ZoneOffset.UTC));
        LlmCostAlertCaptureService capture = new LlmCostAlertCaptureService(
                events, deliveries, services, publisher, time, planPolicy);

        TenantAlertSnapshot tenantSnap = new TenantAlertSnapshot();
        tenantSnap.setName("team");
        tenantSnap.setActivityRecordingEnabled(1);
        when(events.tenantSnapshot(20L)).thenReturn(tenantSnap);
        when(services.findServiceNames(eq(20L), anyCollection())).thenReturn(Map.of(10L, "gpt-4o"));
        CostAlertRecipient admin = new CostAlertRecipient();
        admin.setUserId(1L);
        admin.setRole("ADMIN");
        when(deliveries.recipientSnapshot(20L)).thenReturn(List.of(admin));

        LlmCostBudgetDO model = new LlmCostBudgetDO();
        model.setTenantId(20L);
        model.setServiceId(10L);
        model.setCostLimitEnabled(true);
        model.setDailyLimitFen(new BigDecimal("100"));
        model.setWarningEnabled(true);
        model.setWarningThresholdPercent(80);
        model.setWarningChannels("[\"IN_APP\"]");
        model.setConfigVersion(1L);

        CostBudgetPeriodDO period = new CostBudgetPeriodDO();
        period.setPeriodType("DAY");
        period.setPeriodStart(time.resolve(time.now()).getFirst().start());
        period.setPeriodEnd(time.resolve(time.now()).getFirst().end());
        period.setUsedCostFen(new BigDecimal("85"));

        // 1. 免费版降级后即使存量配置了 IN_APP 阈值预警也不触发 WARNING 事件
        when(access.requireActiveTenant(20L)).thenReturn(snapshot(TenantPlanTier.FREE));
        capture.capture(model, List.of(period));
        verify(events, never()).insert(any(LlmCostAlertEventDO.class));
        verifyNoInteractions(publisher);

        // 2. 标准版降级后模型仅配了 SMS 渠道（过滤后为空）时不写入空壳 WARNING 事件占位
        when(access.requireActiveTenant(20L)).thenReturn(snapshot(TenantPlanTier.STANDARD));
        model.setWarningChannels("[\"SMS\"]");
        capture.capture(model, List.of(period));
        verify(events, never()).insert(any(LlmCostAlertEventDO.class));
        verifyNoInteractions(publisher);

        // 3. 免费版达到 100% 限额时正常发送 LIMIT（仅 IN_APP，不发 EMAIL/SMS）
        when(access.requireActiveTenant(20L)).thenReturn(snapshot(TenantPlanTier.FREE));
        period.setUsedCostFen(new BigDecimal("100"));
        List<LlmCostAlertDeliveryDO> capturedDeliveries = new ArrayList<>();
        doAnswer(inv -> { capturedDeliveries.addAll(inv.getArgument(0)); return null; })
                .when(deliveries).insertBatch(anyList());
        capture.capture(model, List.of(period));
        verify(events, times(1)).insert(any(LlmCostAlertEventDO.class));
        assertEquals(1, capturedDeliveries.size());
        assertEquals("IN_APP", capturedDeliveries.getFirst().getChannel());
    }

    @Test
    void playgroundConfigurationEnforcesPlanMaxLanes() {
        ConfigDTO twoLanes = new ConfigDTO(List.of(
                new LaneDTO(null, "101", new RunConfigDTO()),
                new LaneDTO(null, "102", new RunConfigDTO())
        ), true, null, null);
        ClientException ex = assertThrows(ClientException.class, () -> PlaygroundConfiguration.normalize(twoLanes, 1));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_PLAYGROUND_LANE_LIMIT_EXCEEDED.code(), ex.getErrorCode());
        assertEquals(2, PlaygroundConfiguration.normalize(twoLanes, 2).getLanes().size());
    }

    private TenantSnapshot snapshot(TenantPlanTier tier) {
        return new TenantSnapshot(20L, "team", "TEAM", tier, 0L, 1L, 1, null, null, 1, 1, 1);
    }
}
