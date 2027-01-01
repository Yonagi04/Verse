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
import static org.mockito.Mockito.times;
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
    void configurationAcceptsSupportedBuiltinAndCustomAutoAliasesAndRejectsReservedOrInvalid() {
        WorkbenchTypes.ConfigDTO valid = new WorkbenchTypes.ConfigDTO(
                List.of(
                        new WorkbenchTypes.LaneDTO(UUID.randomUUID().toString(), " AUTO:COST ", new WorkbenchTypes.RunConfigDTO()),
                        new WorkbenchTypes.LaneDTO(UUID.randomUUID().toString(), " AUTO:Coding_Pro-1 ", new WorkbenchTypes.RunConfigDTO())),
                true, null, null);
        WorkbenchTypes.ConfigDTO normalized = PlaygroundConfiguration.normalize(valid, 3);
        assertEquals("auto:cost", normalized.getLanes().get(0).getServiceId());
        assertEquals("auto:coding_pro-1", normalized.getLanes().get(1).getServiceId());

        WorkbenchTypes.ConfigDTO reserved = new WorkbenchTypes.ConfigDTO(
                List.of(new WorkbenchTypes.LaneDTO(UUID.randomUUID().toString(), "auto:default", new WorkbenchTypes.RunConfigDTO())),
                true, null, null);
        ClientException ex = assertThrows(ClientException.class, () -> PlaygroundConfiguration.normalize(reserved, 3));
        assertEquals(PlaygroundErrorCodeEnum.INVALID_CONFIG.code(), ex.getErrorCode());

        WorkbenchTypes.ConfigDTO malformed = new WorkbenchTypes.ConfigDTO(
                List.of(new WorkbenchTypes.LaneDTO(UUID.randomUUID().toString(), "auto:bad space", new WorkbenchTypes.RunConfigDTO())),
                true, null, null);
        ClientException badEx = assertThrows(ClientException.class, () -> PlaygroundConfiguration.normalize(malformed, 3));
        assertEquals(PlaygroundErrorCodeEnum.INVALID_CONFIG.code(), badEx.getErrorCode());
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

    @Test
    void legacySnapshotWithoutSemanticFieldsDeserializesCleanly() {
        String legacyJson = "{\"modelName\":\"deepseek-chat\",\"autoRouted\":true,\"requestedModel\":\"auto\","
                + "\"routingDecision\":{\"requestedModel\":\"auto\",\"effectiveStrategy\":\"BALANCED\","
                + "\"complexityTier\":\"L1_SIMPLE\",\"taskDomain\":\"GENERAL\",\"confidence\":0.85,"
                + "\"actualModelAlias\":\"deepseek-chat\",\"topCandidates\":[]}}";
        WorkbenchTypes.SnapshotDTO parsed = WorkbenchJson.read(legacyJson, WorkbenchTypes.SnapshotDTO.class);
        assertNotNull(parsed.getRoutingDecision());
        assertEquals("deepseek-chat", parsed.getRoutingDecision().getActualModelAlias());
        assertNull(parsed.getRoutingDecision().getClassificationSource());
        assertNull(parsed.getRoutingDecision().getClassifyLatencyMs());
        assertNull(parsed.getRoutingDecision().getSemanticMatchedCategory());
    }

    @Test
    void roundAcceptsTopPZeroAndQueriesAutoOptionsOnlyOnceAcrossMultipleAutoLanes() {
        UserContext actor = new UserContext().setUserId(5L).setCurrentTenantId(200L);
        when(playgroundAccess.requireEnabled(actor, 200L)).thenReturn(snapshot(200L, TenantPlanTier.STANDARD));
        when(routingReadPort.displayNameForAlias(any())).thenReturn("智能路由");
        var caps = new PlaygroundModelParameterPolicy.ModelCapabilities(
                true,
                new PlaygroundModelParameterPolicy.ParameterRange(0.0D, 2.0D),
                new PlaygroundModelParameterPolicy.ParameterRange(0.0D, 1.0D),
                4096L);
        when(routingReadPort.availablePlaygroundAutoOptions(200L)).thenReturn(List.of(
                new LlmRoutingReadPort.VirtualRouteModelOption("auto", "智能路由 · 默认策略", "BALANCED", "自动选路", 128000L, caps),
                new LlmRoutingReadPort.VirtualRouteModelOption("auto:cost", "智能路由 · 成本优先", "COST_FIRST", "低价选路", 128000L, caps)));
        when(usageLookup.findPlaygroundUsage(anyLong(), anyLong(), any())).thenReturn(Optional.empty());

        String lane1 = UUID.randomUUID().toString();
        String lane2 = UUID.randomUUID().toString();
        WorkbenchTypes.RunConfigDTO topPZeroCfg = new WorkbenchTypes.RunConfigDTO(
                "", new BigDecimal("0.0"), new BigDecimal("0"), new BigDecimal("256"));
        WorkbenchTypes.PayloadDTO payload = WorkbenchTypes.PayloadDTO.builder()
                .lanes(List.of(
                        new WorkbenchTypes.LaneDTO(lane1, "auto", topPZeroCfg),
                        new WorkbenchTypes.LaneDTO(lane2, "auto:cost", topPZeroCfg)))
                .synced(true)
                .prefix(List.of())
                .build();
        PlaygroundWorkspaceDO ws = new PlaygroundWorkspaceDO();
        ws.setWorkspaceId(7100L);
        ws.setTenantId(200L);
        ws.setOwnerUserId(5L);
        ws.setKind("GROUP");
        ws.setTitle("新会话");
        ws.setGenerating(0);
        ws.setRevision(1);
        ws.setPayload(WorkbenchJson.write(payload));

        when(workspaceMapper.lock(200L, 5L, 7100L)).thenReturn(ws);
        when(attemptMapper.selectList(any())).thenReturn(List.of());

        WorkbenchTypes.RoundVO round = workbenchService.round(actor, 200L, 7100L, "测试 topP=0", UUID.randomUUID().toString());

        assertEquals(2, round.getAttempts().size());
        assertEquals("PENDING", round.getAttempts().get(0).getStatus());
        assertEquals("PENDING", round.getAttempts().get(1).getStatus());
        verify(routingReadPort, times(1)).availablePlaygroundAutoOptions(200L);

        // 非法负值 topP 仍应被拒绝（A001014）
        WorkbenchTypes.PayloadDTO badPayload = WorkbenchTypes.PayloadDTO.builder()
                .lanes(List.of(new WorkbenchTypes.LaneDTO(
                        lane1, "auto", new WorkbenchTypes.RunConfigDTO("", null, new BigDecimal("-0.01"), null))))
                .synced(true)
                .prefix(List.of())
                .build();
        ws.setGenerating(0);
        ws.setPayload(WorkbenchJson.write(badPayload));
        ClientException badEx = assertThrows(ClientException.class,
                () -> workbenchService.round(actor, 200L, 7100L, "非法 topP", UUID.randomUUID().toString()));
        assertEquals(PlaygroundErrorCodeEnum.INVALID_CONFIG.code(), badEx.getErrorCode());

        // 默认 auto 组停用但自定义组 auto:coding 可用时，按栏位精确判定：auto 栏 FAILED，auto:coding 栏 PENDING
        when(routingReadPort.availablePlaygroundAutoOptions(200L)).thenReturn(List.of(
                new LlmRoutingReadPort.VirtualRouteModelOption("auto:coding", "智能路由 · 代码旗舰池", "QUALITY_FIRST", "研发代码", 200000L, caps)));
        WorkbenchTypes.PayloadDTO mixedPayload = WorkbenchTypes.PayloadDTO.builder()
                .lanes(List.of(
                        new WorkbenchTypes.LaneDTO(lane1, "auto", topPZeroCfg),
                        new WorkbenchTypes.LaneDTO(lane2, "auto:coding", topPZeroCfg)))
                .synced(true)
                .prefix(List.of())
                .build();
        ws.setGenerating(0);
        ws.setPayload(WorkbenchJson.write(mixedPayload));
        WorkbenchTypes.RoundVO mixedRound = workbenchService.round(actor, 200L, 7100L, "对比测试", UUID.randomUUID().toString());
        assertEquals("FAILED", mixedRound.getAttempts().get(0).getStatus());
        assertEquals("PENDING", mixedRound.getAttempts().get(1).getStatus());
        assertEquals("智能路由 · 代码旗舰池", mixedRound.getAttempts().get(1).getSnapshot().getModelName());
    }

    @Test
    void forkRestoresTargetSnapshotAutoAliasOrRealServiceIdAcrossAllThreeBranches() {
        UserContext actor = new UserContext().setUserId(5L).setCurrentTenantId(200L);
        when(playgroundAccess.requireEnabled(actor, 200L)).thenReturn(snapshot(200L, TenantPlanTier.STANDARD));

        String laneAuto = UUID.randomUUID().toString();
        String laneFixed = UUID.randomUUID().toString();
        WorkbenchTypes.PayloadDTO sourcePayload = WorkbenchTypes.PayloadDTO.builder()
                .lanes(List.of(
                        new WorkbenchTypes.LaneDTO(laneAuto, "auto", new WorkbenchTypes.RunConfigDTO()),
                        new WorkbenchTypes.LaneDTO(laneFixed, "9999", new WorkbenchTypes.RunConfigDTO())))
                .synced(false)
                .prefix(List.of())
                .build();
        PlaygroundWorkspaceDO source = new PlaygroundWorkspaceDO();
        source.setWorkspaceId(7200L);
        source.setTenantId(200L);
        source.setOwnerUserId(5L);
        source.setKind("GROUP");
        source.setTitle("原会话");
        source.setGenerating(0);
        source.setRevision(1);
        source.setPayload(WorkbenchJson.write(sourcePayload));

        // 捕获 create 插入的新分叉工作区供 owned(..., false) 回读
        java.util.concurrent.atomic.AtomicReference<PlaygroundWorkspaceDO> createdHolder =
                new java.util.concurrent.atomic.AtomicReference<>();
        org.mockito.Mockito.doAnswer(inv -> {
            PlaygroundWorkspaceDO inserted = inv.getArgument(0);
            createdHolder.set(inserted);
            return 1;
        }).when(workspaceMapper).insert(any(PlaygroundWorkspaceDO.class));
        when(workspaceMapper.lock(200L, 5L, 7200L)).thenReturn(source);
        when(playgroundAccess.requireWorkspace(eq(actor), eq(200L), anyLong()))
                .thenAnswer(inv -> createdHolder.get());

        // 分支 1：已完成 auto 尝试（serviceId 已回写真实服务 1002L，但快照记录 autoRouted=true & requestedModel=auto:cost）
        PlaygroundAttemptDO completedAuto = autoPendingAttempt(5L, 200L, 9101L, 7200L, "auto:cost");
        completedAuto.setLaneId(laneAuto);
        completedAuto.setServiceId(1002L);
        completedAuto.setStatus("COMPLETED");
        completedAuto.setPrompt("问题1");
        completedAuto.setReply("回答1");
        when(attemptMapper.selectOne(any())).thenReturn(completedAuto);
        when(attemptMapper.selectList(any())).thenReturn(List.of(completedAuto));

        WorkbenchRequestsDTO.ForkReqDTO req1 = new WorkbenchRequestsDTO.ForkReqDTO();
        req1.setAttemptId("9101");
        req1.setBefore(false);
        WorkbenchTypes.WorkspaceVO branch1 = workbenchService.fork(actor, 200L, 7200L, req1);
        assertEquals("auto:cost", branch1.getPayload().getLanes().getFirst().getServiceId());
        assertEquals(2, branch1.getPayload().getPrefix().size());
        assertEquals("回答1", branch1.getPayload().getPrefix().get(1).getContent());

        // 分支 2：失败且 before=true 的 auto 尝试（serviceId 仍为哨兵 0L，快照 requestedModel=auto:quality）
        PlaygroundAttemptDO failedAuto = autoPendingAttempt(5L, 200L, 9102L, 7200L, "auto:quality");
        failedAuto.setLaneId(laneAuto);
        failedAuto.setRoundNo(2);
        failedAuto.setServiceId(0L);
        failedAuto.setStatus("FAILED");
        when(attemptMapper.selectOne(any())).thenReturn(failedAuto);
        when(attemptMapper.selectList(any())).thenReturn(List.of(completedAuto, failedAuto));

        WorkbenchRequestsDTO.ForkReqDTO req2 = new WorkbenchRequestsDTO.ForkReqDTO();
        req2.setAttemptId("9102");
        req2.setBefore(true);
        WorkbenchTypes.WorkspaceVO branch2 = workbenchService.fork(actor, 200L, 7200L, req2);
        assertEquals("auto:quality", branch2.getPayload().getLanes().getFirst().getServiceId());
        assertEquals(2, branch2.getPayload().getPrefix().size());

        // 分支 3：固定模型已完成尝试（优先还原目标尝试真实 serviceId=1009，而非源栏位 9999）
        PlaygroundAttemptDO fixedCompleted = new PlaygroundAttemptDO();
        fixedCompleted.setAttemptId(9103L);
        fixedCompleted.setRequestId("req-9103");
        fixedCompleted.setTenantId(200L);
        fixedCompleted.setOwnerUserId(5L);
        fixedCompleted.setWorkspaceId(7200L);
        fixedCompleted.setRoundId(UUID.randomUUID().toString());
        fixedCompleted.setRoundNo(1);
        fixedCompleted.setLaneId(laneFixed);
        fixedCompleted.setAttemptNo(1);
        fixedCompleted.setServiceId(1009L);
        fixedCompleted.setPrompt("固定问题");
        fixedCompleted.setReply("固定回答");
        fixedCompleted.setStatus("COMPLETED");
        WorkbenchTypes.SnapshotDTO fixedSnap = WorkbenchTypes.SnapshotDTO.builder()
                .config(new WorkbenchTypes.RunConfigDTO("", new BigDecimal("0.3"), null, null))
                .modelName("gpt-4o")
                .autoRouted(false)
                .build();
        fixedCompleted.setSnapshot(WorkbenchJson.write(fixedSnap));
        when(attemptMapper.selectOne(any())).thenReturn(fixedCompleted);
        when(attemptMapper.selectList(any())).thenReturn(List.of(fixedCompleted));

        WorkbenchRequestsDTO.ForkReqDTO req3 = new WorkbenchRequestsDTO.ForkReqDTO();
        req3.setAttemptId("9103");
        req3.setBefore(false);
        WorkbenchTypes.WorkspaceVO branch3 = workbenchService.fork(actor, 200L, 7200L, req3);
        assertEquals("1009", branch3.getPayload().getLanes().getFirst().getServiceId());
        assertEquals(new BigDecimal("0.3"), branch3.getPayload().getLanes().getFirst().getConfig().getTemperature());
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
