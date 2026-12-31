package com.yonagi.verse.modules.playground.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.yonagi.verse.common.convention.exception.ClientException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LlmForwardService;
import com.yonagi.verse.modules.llm.api.LlmModelReadPort;
import com.yonagi.verse.modules.llm.api.LlmRoutingReadPort;
import com.yonagi.verse.modules.llm.api.PlaygroundAutoStreamResult;
import com.yonagi.verse.modules.llm.api.PlaygroundModelParameterPolicy;
import com.yonagi.verse.modules.llm.api.PlaygroundRouteDecision;
import com.yonagi.verse.modules.llm.api.PricingResolverPort;
import com.yonagi.verse.modules.playground.domain.PlaygroundErrorCodeEnum;
import com.yonagi.verse.modules.playground.infra.entity.PlaygroundAttemptDO;
import com.yonagi.verse.modules.playground.infra.entity.PlaygroundWorkspaceDO;
import com.yonagi.verse.modules.playground.infra.mapper.PlaygroundAttemptMapper;
import com.yonagi.verse.modules.playground.infra.mapper.PlaygroundWorkspaceMapper;
import com.yonagi.verse.modules.playground.infra.resilience.PlaygroundRateLimiter;
import com.yonagi.verse.modules.playground.web.PlaygroundController;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchRequestsDTO;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.usage.api.TokenUsageLookupPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PlaygroundAutoRoutingTest {

    private PlaygroundService playgroundService;
    private PlaygroundAccessPolicy playgroundAccess;
    private PlaygroundWorkspaceMapper workspaceMapper;
    private PlaygroundAttemptMapper attemptMapper;
    private LlmModelReadPort llmModels;
    private TokenUsageLookupPort usageLookup;
    private PricingResolverPort pricingResolver;
    private PlaygroundRateLimiter rateLimiter;
    private LlmForwardService forwardService;
    private PlaygroundAttemptFinalizer finalizer;
    private WorkbenchModelPricingAssembler pricingAssembler;
    private LlmRoutingReadPort routingReadPort;
    private PlaygroundWorkbenchService workbenchService;

    @BeforeAll
    static void initMybatisLambdaCache() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), PlaygroundAttemptDO.class);
    }

    @BeforeEach
    void setUp() {
        playgroundService = mock(PlaygroundService.class);
        playgroundAccess = mock(PlaygroundAccessPolicy.class);
        workspaceMapper = mock(PlaygroundWorkspaceMapper.class);
        attemptMapper = mock(PlaygroundAttemptMapper.class);
        llmModels = mock(LlmModelReadPort.class);
        usageLookup = mock(TokenUsageLookupPort.class);
        pricingResolver = mock(PricingResolverPort.class);
        rateLimiter = mock(PlaygroundRateLimiter.class);
        forwardService = mock(LlmForwardService.class);
        finalizer = mock(PlaygroundAttemptFinalizer.class);
        pricingAssembler = mock(WorkbenchModelPricingAssembler.class);
        routingReadPort = mock(LlmRoutingReadPort.class);

        workbenchService = new PlaygroundWorkbenchService(
                playgroundService, playgroundAccess, workspaceMapper, attemptMapper,
                llmModels, usageLookup, pricingResolver, rateLimiter,
                forwardService, finalizer, pricingAssembler);
        workbenchService.setLlmRoutingReadPort(routingReadPort);
    }

    @Test
    void configurationAcceptsSupportedAutoAliasesAndRejectsUnknownAutoAlias() {
        WorkbenchTypes.ConfigDTO valid = new WorkbenchTypes.ConfigDTO(
                List.of(new WorkbenchTypes.LaneDTO(UUID.randomUUID().toString(), " AUTO:COST ", new WorkbenchTypes.RunConfigDTO())),
                true, null, null);
        WorkbenchTypes.ConfigDTO normalized = PlaygroundConfiguration.normalize(valid, 3);
        assertEquals("auto:cost", normalized.getLanes().getFirst().getServiceId());

        WorkbenchTypes.ConfigDTO invalid = new WorkbenchTypes.ConfigDTO(
                List.of(new WorkbenchTypes.LaneDTO(UUID.randomUUID().toString(), "auto:fast", new WorkbenchTypes.RunConfigDTO())),
                true, null, null);
        ClientException ex = assertThrows(ClientException.class, () -> PlaygroundConfiguration.normalize(invalid, 3));
        assertEquals(PlaygroundErrorCodeEnum.INVALID_CONFIG.code(), ex.getErrorCode());
    }

    @Test
    void createRejectsFreeTenantUsingAutoLane() {
        UserContext actor = new UserContext().setUserId(1L).setCurrentTenantId(100L);
        when(playgroundAccess.requireEnabled(actor, 100L)).thenReturn(snapshot(100L, TenantPlanTier.FREE));

        WorkbenchTypes.ConfigDTO cfg = new WorkbenchTypes.ConfigDTO(
                List.of(new WorkbenchTypes.LaneDTO(null, "auto", new WorkbenchTypes.RunConfigDTO())),
                true, null, null);
        ClientException ex = assertThrows(ClientException.class,
                () -> workbenchService.create(actor, 100L, "GROUP",
                        new WorkbenchRequestsDTO.CreateReqDTO("测试", null, cfg)));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), ex.getErrorCode());
    }

    @Test
    void modelsPrependsVirtualAutoOptionsWithDynamicAggregatedCapabilities() {
        UserContext actor = new UserContext().setUserId(1L).setCurrentTenantId(200L);
        WorkbenchTypes.ModelVO realModel = new WorkbenchTypes.ModelVO(
                "1001", "deepseek-chat", "deepseek", null, 64000L,
                new WorkbenchTypes.CapabilitiesVO(true, null, null, null), null);
        when(pricingAssembler.modelMetadata(actor, 200L)).thenReturn(List.of(realModel));
        when(pricingAssembler.withCurrentPrices(200L, List.of(realModel))).thenReturn(List.of(realModel));
        when(routingReadPort.availablePlaygroundAutoOptions(200L)).thenReturn(List.of(
                new LlmRoutingReadPort.VirtualRouteModelOption(
                        "auto", "智能路由 · 默认策略", "BALANCED", "自动选路", 128000L,
                        new PlaygroundModelParameterPolicy.ModelCapabilities(true, null, null, null))));

        List<WorkbenchTypes.ModelVO> result = workbenchService.models(actor, 200L);

        assertEquals(2, result.size());
        assertEquals("auto", result.getFirst().getServiceId());
        assertTrue(Boolean.TRUE.equals(result.getFirst().getVirtualRoute()));
        assertNull(result.getFirst().getCapabilities().getTemperature());
        assertEquals("1001", result.get(1).getServiceId());
    }

    @Test
    void streamAbandonsBudgetAndSkipsAcceptedWhenConcurrentStopWinsWriteback() {
        UserContext actor = new UserContext().setUserId(5L).setCurrentTenantId(200L);
        when(playgroundAccess.requireEnabled(actor, 200L)).thenReturn(snapshot(200L, TenantPlanTier.STANDARD));

        PlaygroundAttemptDO attempt = autoPendingAttempt(5L, 200L, 9001L, 7001L, "auto:cost");
        PlaygroundAttemptDO stoppedAttempt = autoPendingAttempt(5L, 200L, 9001L, 7001L, "auto:cost");
        stoppedAttempt.setStatus("STOPPED");

        when(attemptMapper.selectOne(any())).thenReturn(attempt, stoppedAttempt);
        when(playgroundAccess.requireWorkspace(actor, 200L, 7001L)).thenReturn(new PlaygroundWorkspaceDO());
        // 第 1 次 update 是 CAS PENDING -> STREAMING（返回 1），第 2 次是条件回写 WHERE status='STREAMING'（并发 stop 返回 0）
        when(attemptMapper.update(any())).thenReturn(1, 0);
        when(usageLookup.findPlaygroundUsage(anyLong(), anyLong(), any())).thenReturn(Optional.empty());

        AtomicInteger abandonCalls = new AtomicInteger();
        PlaygroundRouteDecision decision = sampleDecision(1002L, "deepseek-chat");
        when(forwardService.playgroundAutoChatStream(eq(actor), eq("auto:cost"), any(), any(), any(), any()))
                .thenReturn(new PlaygroundAutoStreamResult(Flux.empty(), decision, abandonCalls::incrementAndGet));

        List<ServerSentEvent<String>> events = workbenchService.stream(actor, 200L, 9001L).collectList().block();

        assertEquals(1, abandonCalls.get());
        assertNotNull(events);
        assertEquals(1, events.size());
        assertEquals("completed", events.getFirst().event());
        verify(rateLimiter).check(eq(200L), eq(0L), anyInt(), anyInt());
    }

    @Test
    void streamNormalizesSharedRateLimitA000802ToA001007() {
        UserContext actor = new UserContext().setUserId(5L).setCurrentTenantId(200L);
        when(playgroundAccess.requireEnabled(actor, 200L)).thenReturn(snapshot(200L, TenantPlanTier.STANDARD));

        PlaygroundAttemptDO attempt = autoPendingAttempt(5L, 200L, 9002L, 7001L, "auto");
        when(attemptMapper.selectOne(any())).thenReturn(attempt);
        when(playgroundAccess.requireWorkspace(actor, 200L, 7001L)).thenReturn(new PlaygroundWorkspaceDO());
        when(attemptMapper.update(any())).thenReturn(1);
        when(forwardService.playgroundAutoChatStream(eq(actor), eq("auto"), any(), any(), any(), any()))
                .thenThrow(new ClientException(LlmForwardErrorCodeEnum.RATE_LIMIT_EXCEEDED));

        ClientException ex = assertThrows(ClientException.class,
                () -> workbenchService.stream(actor, 200L, 9002L));
        assertEquals(PlaygroundErrorCodeEnum.SHARED_LIMIT.code(), ex.getErrorCode());
    }

    @Test
    void controllerMapsRouterFailedB000801ToHttp503() {
        var resp = PlaygroundController.failure(new ClientException(LlmForwardErrorCodeEnum.ROUTER_FAILED));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resp.getStatusCode());
    }

    @Test
    void retryResetsAutoAttemptSnapshotAndServiceIdSentinel() {
        UserContext actor = new UserContext().setUserId(5L).setCurrentTenantId(200L);
        when(playgroundAccess.requireEnabled(actor, 200L)).thenReturn(snapshot(200L, TenantPlanTier.STANDARD));
        when(routingReadPort.displayNameForAlias("auto:quality")).thenReturn("智能路由 · 质量优先");
        when(usageLookup.findPlaygroundUsage(anyLong(), anyLong(), any())).thenReturn(Optional.empty());

        PlaygroundAttemptDO failed = autoPendingAttempt(5L, 200L, 9003L, 7001L, "auto:quality");
        failed.setServiceId(1002L);
        failed.setStatus("FAILED");
        WorkbenchTypes.SnapshotDTO oldSnap = WorkbenchJson.read(failed.getSnapshot(), WorkbenchTypes.SnapshotDTO.class)
                .toBuilder()
                .modelName("claude-sonnet")
                .provider("anthropic")
                .routingDecision(WorkbenchTypes.RoutingDecisionVO.builder().actualModelAlias("claude-sonnet").build())
                .build();
        failed.setSnapshot(WorkbenchJson.write(oldSnap));

        PlaygroundWorkspaceDO ws = new PlaygroundWorkspaceDO();
        ws.setWorkspaceId(7001L);
        ws.setTenantId(200L);
        ws.setOwnerUserId(5L);
        ws.setGenerating(0);

        when(attemptMapper.selectOne(any())).thenReturn(failed);
        when(workspaceMapper.lock(200L, 5L, 7001L)).thenReturn(ws);
        when(attemptMapper.selectList(any())).thenReturn(List.of(failed));

        WorkbenchTypes.AttemptVO retried = workbenchService.retry(actor, 200L, 9003L, UUID.randomUUID().toString());

        assertEquals("0", retried.getServiceId());
        assertNull(retried.getSnapshot().getRoutingDecision());
        assertNull(retried.getSnapshot().getProvider());
        assertEquals("智能路由 · 质量优先", retried.getSnapshot().getModelName());
        assertEquals("auto:quality", retried.getSnapshot().getRequest().getModel());
    }

    private static TenantSnapshot snapshot(Long tenantId, TenantPlanTier tier) {
        return new TenantSnapshot(tenantId, "T", "TEAM", tier, 0L, 1L, 1, null, null, 1, 1, 1);
    }

    private static PlaygroundAttemptDO autoPendingAttempt(Long userId, Long tenantId,
                                                          Long attemptId, Long workspaceId,
                                                          String alias) {
        PlaygroundAttemptDO attempt = new PlaygroundAttemptDO();
        attempt.setAttemptId(attemptId);
        attempt.setRequestId("req-" + attemptId);
        attempt.setTenantId(tenantId);
        attempt.setOwnerUserId(userId);
        attempt.setWorkspaceId(workspaceId);
        attempt.setRoundId(UUID.randomUUID().toString());
        attempt.setRoundNo(1);
        attempt.setLaneId(UUID.randomUUID().toString());
        attempt.setAttemptNo(1);
        attempt.setServiceId(0L);
        attempt.setPrompt("你好");
        attempt.setReply("");
        attempt.setStatus("PENDING");
        attempt.setCreateTime(LocalDateTime.now());
        attempt.setUpdateTime(LocalDateTime.now());

        WorkbenchTypes.RunConfigDTO cfg = new WorkbenchTypes.RunConfigDTO("", new BigDecimal("0.5"), null, null);
        WorkbenchTypes.RequestDTO req = new WorkbenchTypes.RequestDTO(
                alias, List.of(new WorkbenchTypes.MessageDTO("user", "你好")), true,
                new BigDecimal("0.5"), null, null);
        WorkbenchTypes.SnapshotDTO snap = WorkbenchTypes.SnapshotDTO.builder()
                .request(req)
                .config(cfg)
                .modelName("智能路由")
                .autoRouted(true)
                .requestedModel(alias)
                .build();
        attempt.setSnapshot(WorkbenchJson.write(snap));
        return attempt;
    }

    private static PlaygroundRouteDecision sampleDecision(Long serviceId, String alias) {
        return new PlaygroundRouteDecision(
                "auto:cost", "COST_FIRST", "L1_SIMPLE", "GENERAL", 0.85D, false,
                3L, 1, serviceId, alias, "deepseek", alias,
                0.8D, 0.95D, 0.9D, 1.0D, 0.91D, 0.05D, false, false, 1,
                List.of(new PlaygroundRouteDecision.CandidateBrief(serviceId, alias, "deepseek", 0.91D, 0.05D, true)));
    }
}
