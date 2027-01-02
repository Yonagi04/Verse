package com.yonagi.verse.modules.llm.service.routing;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.RequestFeatureExtractor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.TaskDomain;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceRouteProfileDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRoutePolicyMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceRouteProfileMapper;
import com.yonagi.verse.modules.llm.infra.routing.ModelCatalogRegistry;
import com.yonagi.verse.modules.llm.service.LlmMetadataService;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRoutePolicyRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRoutePolicyUpdateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmServiceRouteProfileUpdateReqDTO;
import com.yonagi.verse.modules.llm.web.openapi.LlmOpenApiErrorStatusContributor;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmRoutingManageServiceTest {

    private TenantAccessPort tenantAccess;
    private UserDirectoryPort userDirectory;
    private TenantActivityPort activityRecorder;
    private LlmRoutingProperties routingProperties;
    private LlmRoutePolicyMapper policyMapper;
    private LlmServiceRouteProfileMapper profileMapper;
    private LlmServiceMapper serviceMapper;
    private LlmServiceCapabilityMapper capabilityMapper;
    private LlmMetadataService metadataService;
    private PricingResolver pricingResolver;
    private SmartModelRouter smartModelRouter;
    private LlmRoutingShadowCoordinator shadowCoordinator;
    private LlmRoutingManageService service;

    @BeforeAll
    static void initMybatisLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, LlmRoutePolicyDO.class);
        TableInfoHelper.initTableInfo(assistant, LlmServiceRouteProfileDO.class);
        TableInfoHelper.initTableInfo(assistant, LlmServiceDO.class);
        TableInfoHelper.initTableInfo(assistant, LlmServiceCapabilityDO.class);
    }

    @BeforeEach
    void setUp() {
        tenantAccess = mock(TenantAccessPort.class);
        userDirectory = mock(UserDirectoryPort.class);
        activityRecorder = mock(TenantActivityPort.class);
        routingProperties = new LlmRoutingProperties();
        policyMapper = mock(LlmRoutePolicyMapper.class);
        profileMapper = mock(LlmServiceRouteProfileMapper.class);
        serviceMapper = mock(LlmServiceMapper.class);
        capabilityMapper = mock(LlmServiceCapabilityMapper.class);
        metadataService = mock(LlmMetadataService.class);
        pricingResolver = mock(PricingResolver.class);
        smartModelRouter = mock(SmartModelRouter.class);
        shadowCoordinator = mock(LlmRoutingShadowCoordinator.class);
        when(capabilityMapper.selectList(any())).thenReturn(List.of());

        // 为 toPolicyConfig(null) 注入真实 properties，使用一个小型真实实例代理
        SmartModelRouter realPolicyConverter = new SmartModelRouter(
                routingProperties, null, null, null, null, null, null, null,
                null, null, null, null, null, null);
        when(smartModelRouter.toPolicyConfig(any())).thenAnswer(inv -> realPolicyConverter.toPolicyConfig(inv.getArgument(0)));

        RoutingModelEligibilityHelper eligibilityHelper =
                new RoutingModelEligibilityHelper(capabilityMapper, pricingResolver);
        service = new LlmRoutingManageService(
                tenantAccess, userDirectory, activityRecorder, routingProperties,
                policyMapper, profileMapper, serviceMapper, metadataService,
                eligibilityHelper, new ModelCapabilityProfileResolver(new ModelCatalogRegistry()),
                smartModelRouter, shadowCoordinator);
    }

    @Test
    void freeTenantCanReadDefaultPolicyViewButIsBlockedFromMutationsAndSimulate() {
        TenantSnapshot free = tenant(10L, TenantPlanTier.FREE);
        when(tenantAccess.requireMember(1L, 10L)).thenReturn(free);
        when(tenantAccess.lockActiveTenantForShare(10L)).thenReturn(free);
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.of(activeUser(1L)));
        when(serviceMapper.selectList(any())).thenReturn(List.of());

        LlmRoutePolicyRespDTO view = service.getPolicy(1L, 10L);
        assertFalse(view.isEntitled());
        assertFalse(view.isEnabled());
        assertEquals("BALANCED", view.getDefaultStrategy());

        ClientException updateEx = assertThrows(ClientException.class,
                () -> service.updatePolicy(1L, 10L, validPolicyReq(0L)));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), updateEx.getErrorCode());

        LlmServiceRouteProfileUpdateReqDTO profileReq = new LlmServiceRouteProfileUpdateReqDTO();
        profileReq.setParticipateInAuto(false);
        profileReq.setPriorityBoost(0);
        ClientException profileEx = assertThrows(ClientException.class,
                () -> service.updateModelProfile(1L, 10L, 100L, profileReq));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), profileEx.getErrorCode());

        LlmRouteSimulateReqDTO simReq = new LlmRouteSimulateReqDTO();
        simReq.setPrompt("hello");
        ClientException simEx = assertThrows(ClientException.class, () -> service.simulate(1L, 10L, simReq));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), simEx.getErrorCode());
    }

    @Test
    void updatePolicyValidatesWeightsAndEnforcesOptimisticLockIncludingFirstInsertRace() {
        TenantSnapshot std = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.lockActiveTenantForShare(10L)).thenReturn(std);
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.of(activeUser(1L)));
        when(serviceMapper.selectList(any())).thenReturn(List.of());

        // 1. 权重之和 != 100 -> A000719
        LlmRoutePolicyUpdateReqDTO badWeights = validPolicyReq(0L);
        badWeights.setWeightCapability(50);
        badWeights.setWeightCost(30);
        badWeights.setWeightLatency(10);
        badWeights.setWeightAvailability(5);
        ClientException badEx = assertThrows(ClientException.class, () -> service.updatePolicy(1L, 10L, badWeights));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID.code(), badEx.getErrorCode());

        // 2. 首次并发插入触发 DuplicateKeyException -> 转为 A000718
        when(policyMapper.selectOne(any())).thenReturn(null);
        when(policyMapper.insert(any(LlmRoutePolicyDO.class))).thenThrow(new DuplicateKeyException("uk_tenant_alias"));
        ClientException raceEx = assertThrows(ClientException.class,
                () -> service.updatePolicy(1L, 10L, validPolicyReq(0L)));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_POLICY_VERSION_CONFLICT.code(), raceEx.getErrorCode());

        // 3. 已有策略但版本号过期 -> A000718
        LlmRoutePolicyDO existing = new LlmRoutePolicyDO();
        existing.setId(5L);
        existing.setPolicyId(500L);
        existing.setTenantId(10L);
        existing.setRouteAlias("auto");
        existing.setEnabled(1);
        existing.setDefaultStrategy("BALANCED");
        existing.setVersion(2L);
        when(policyMapper.selectOne(any())).thenReturn(existing);
        when(policyMapper.update(any(), any())).thenReturn(0);
        ClientException staleEx = assertThrows(ClientException.class,
                () -> service.updatePolicy(1L, 10L, validPolicyReq(1L)));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_POLICY_VERSION_CONFLICT.code(), staleEx.getErrorCode());

        // 4. 正常更新成功并即时通知本地 ShadowCoordinator 与记录动态
        when(policyMapper.update(any(), any())).thenReturn(1);
        LlmRoutePolicyUpdateReqDTO okReq = validPolicyReq(2L);
        okReq.setShadowModeEnabled(true);
        LlmRoutePolicyRespDTO resp = service.updatePolicy(1L, 10L, okReq);
        assertEquals(3L, resp.getVersion());
        assertTrue(resp.isShadowModeEnabled());
        assertNotNull(resp.getUpdatedAt());
        verify(shadowCoordinator).updateLocalTenantState(10L, true);
        verify(activityRecorder).record(eq(10L), any());
    }

    @Test
    void updateModelProfileMasksCrossTenantServiceIdAndUpsertsOwnService() {
        TenantSnapshot std = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.lockActiveTenantForShare(10L)).thenReturn(std);
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.of(activeUser(1L)));

        LlmServiceRouteProfileUpdateReqDTO req = new LlmServiceRouteProfileUpdateReqDTO();
        req.setParticipateInAuto(true);
        req.setCapabilityTier(3);
        req.setGeneralScore(88);
        req.setPriorityBoost(5);

        // 跨租户 serviceId 不存在 -> 统一报 LLM_SERVICE_IS_NOT_EXIST
        when(serviceMapper.lockByServiceId(10L, 999L)).thenReturn(null);
        ClientException notFound = assertThrows(ClientException.class,
                () -> service.updateModelProfile(1L, 10L, 999L, req));
        assertEquals(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST.code(), notFound.getErrorCode());

        // 本租户服务成功 upsert 并写租户动态
        LlmServiceDO own = LlmServiceDO.builder().serviceId(101L).tenantId(10L).name("my-gpt").status(1).build();
        when(serviceMapper.lockByServiceId(10L, 101L)).thenReturn(101L);
        when(serviceMapper.selectOne(any())).thenReturn(own);
        assertTrue(service.updateModelProfile(1L, 10L, 101L, req));
        verify(profileMapper).upsert(any());
        verify(activityRecorder).record(eq(10L), any());
    }

    @Test
    void simulateSupportsResponsesAndOpenApiStatusContributorMapsRoutingCodes() {
        TenantSnapshot std = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.requireMember(1L, 10L)).thenReturn(std);
        SmartModelRouter.SimulationOutcome outcome = new SmartModelRouter.SimulationOutcome(
                RoutePolicyConfig.defaultConfig(true),
                RouteStrategy.COST_FIRST,
                RouteStrategy.COST_FIRST.defaultWeights(),
                new RequestFeatureExtractor().extract("{\"model\":\"auto\",\"input\":\"hi\"}", ModelOperation.RESPONSES),
                new ComplexityAssessment(ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL, 10, 0.9D, false),
                List.of(),
                List.of(),
                1L);
        when(smartModelRouter.simulate(eq(std), eq(ModelOperation.RESPONSES), any(), eq(RouteStrategy.COST_FIRST), any()))
                .thenReturn(outcome);

        LlmRouteSimulateReqDTO simReq = new LlmRouteSimulateReqDTO();
        simReq.setOperation("RESPONSES");
        simReq.setPrompt("解释量子隧穿");
        simReq.setStrategy("COST_FIRST");
        simReq.setStructuredOutput(true);
        LlmRouteSimulateRespDTO resp = service.simulate(1L, 10L, simReq);
        assertEquals("RESPONSES", resp.getOperation());
        assertEquals("COST_FIRST", resp.getEffectiveStrategy());
        assertEquals("L1_SIMPLE", resp.getComplexityTier());

        LlmOpenApiErrorStatusContributor contributor = new LlmOpenApiErrorStatusContributor();
        assertEquals(HttpStatus.BAD_REQUEST, contributor.resolve(LlmManageErrorCodeEnum.LLM_NAME_RESERVED.code(), "").orElseThrow().status());
        assertEquals(HttpStatus.CONFLICT, contributor.resolve(LlmManageErrorCodeEnum.LLM_ROUTING_POLICY_VERSION_CONFLICT.code(), "").orElseThrow().status());
        assertEquals(HttpStatus.BAD_REQUEST, contributor.resolve(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID.code(), "").orElseThrow().status());
    }

    @Test
    void getPolicyAggregatesModelProfilesPricingAndFirstInsertSucceedsWithCustomWeights() {
        TenantSnapshot std = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.requireMember(1L, 10L)).thenReturn(std);
        when(tenantAccess.lockActiveTenantForShare(10L)).thenReturn(std);
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.of(activeUser(1L)));

        LlmServiceDO m1 = LlmServiceDO.builder()
                .serviceId(101L).tenantId(10L).name("mini").provider("openai").modelName("gpt-4o-mini").status(1).build();
        LlmServiceDO m2 = LlmServiceDO.builder()
                .serviceId(102L).tenantId(10L).name("custom-llm").provider("custom").modelName("corp-v1").status(1).build();
        when(serviceMapper.selectList(any())).thenReturn(new java.util.ArrayList<>(List.of(m2, m1)));
        when(metadataService.tagsByServiceIds(any())).thenReturn(Map.of(101L, List.of("tool-calling")));
        com.yonagi.verse.modules.llm.infra.entity.LlmServiceRouteProfileDO override =
                new com.yonagi.verse.modules.llm.infra.entity.LlmServiceRouteProfileDO();
        override.setServiceId(102L);
        override.setParticipateInAuto(0);
        override.setCapabilityTier(3);
        override.setGeneralScore(90);
        override.setPriorityBoost(5);
        when(profileMapper.selectList(any())).thenReturn(List.of(override));
        when(pricingResolver.resolveBatch(eq(10L), any(), any())).thenReturn(Map.of(
                101L, new com.yonagi.verse.modules.usage.api.PricingSnapshot(
                        1L, com.yonagi.verse.modules.usage.api.BillingMode.TOKEN, "CNY",
                        com.yonagi.verse.modules.usage.api.PricePeriodType.BASE, null,
                        new java.math.BigDecimal("10"), new java.math.BigDecimal("10"),
                        new java.math.BigDecimal("20"), null, java.time.Instant.EPOCH, null),
                102L, new com.yonagi.verse.modules.usage.api.PricingSnapshot(
                        2L, com.yonagi.verse.modules.usage.api.BillingMode.REQUEST, "CNY",
                        com.yonagi.verse.modules.usage.api.PricePeriodType.BASE, null,
                        null, null, null, new java.math.BigDecimal("500"), java.time.Instant.EPOCH, null)
        ));

        // 1. getPolicy 完整合并模型画像、覆写、定价分位并按 serviceId 排序（未落库时 updatedAt 为空）
        when(policyMapper.selectOne(any())).thenReturn(null);
        LlmRoutePolicyRespDTO view = service.getPolicy(1L, 10L);
        assertTrue(view.isEntitled());
        assertTrue(view.isEnabled());
        assertNull(view.getUpdatedAt());
        assertEquals(2, view.getModels().size());
        assertEquals(101L, view.getModels().get(0).getServiceId());
        assertEquals("CATALOG", view.getModels().get(0).getProfileSource());
        assertFalse(view.getModels().get(1).isParticipateInAuto());
        assertEquals("TENANT_OVERRIDE", view.getModels().get(1).getProfileSource());

        // 2. 首次保存（expectedVersion=0 + 合法自定义四维权重和=100）返回非空 updatedAt
        LlmRoutePolicyUpdateReqDTO firstInsert = validPolicyReq(0L);
        firstInsert.setWeightCapability(40);
        firstInsert.setWeightCost(30);
        firstInsert.setWeightLatency(20);
        firstInsert.setWeightAvailability(10);
        LlmRoutePolicyRespDTO created = service.updatePolicy(1L, 10L, firstInsert);
        assertEquals(1L, created.getVersion());
        assertEquals(40, created.getWeightCapability());
        assertNotNull(created.getUpdatedAt());
        verify(policyMapper).insert(any(LlmRoutePolicyDO.class));

        // 3. Chat Completions Dry-Run（携带 systemPrompt + tools + image + reasoningEffort + maxOutputTokens）
        LlmRouteSimulateReqDTO chatSim = new LlmRouteSimulateReqDTO();
        chatSim.setOperation("CHAT_COMPLETIONS");
        chatSim.setPrompt("请分析图片并调用工具");
        chatSim.setSystemPrompt("你是资深工程师");
        chatSim.setStream(true);
        chatSim.setHasTools(true);
        chatSim.setHasImage(true);
        chatSim.setStructuredOutput(true);
        chatSim.setReasoningEffort("high");
        chatSim.setMaxOutputTokens(2048);

        com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor desc =
                new com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor(
                        101L, "mini", "openai", "gpt-4o-mini", null, 128_000L, 4096L, null, null,
                        Map.of(ModelOperation.CHAT_COMPLETIONS, com.yonagi.verse.modules.llm.api.UpstreamProtocol.OPENAI_COMPAT),
                        java.util.Set.of(), true, null, null, null, null, 0);
        com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer.ScoredCandidate sc =
                new com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer.ScoredCandidate(
                        desc, new com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfile(2, 80, 80, 80, 80, 0, "CATALOG"),
                        80D, 1.2D, false, 0.8D, 0.9D, 0.85D, 1.0D, 0D, 0.88D, false, false);
        ComplexityAssessment semanticAssessment = new ComplexityAssessment(
                ComplexityTier.L4_REASONING, TaskDomain.REASONING, 90, 0.9D, false,
                com.yonagi.verse.modules.llm.domain.routing.ClassificationSource.SEMANTIC_HYBRID,
                9L,
                new ComplexityAssessment.SemanticDiagnostic(
                        false, ComplexityTier.L1_SIMPLE, TaskDomain.GENERAL,
                        ComplexityTier.L4_REASONING, TaskDomain.REASONING, false,
                        0.86D, 0.91D, 0.78D, "l4-reason-math-01", "数学证明与公式推导", false));
        SmartModelRouter.SimulationOutcome richOutcome = new SmartModelRouter.SimulationOutcome(
                RoutePolicyConfig.defaultConfig(true),
                RouteStrategy.BALANCED,
                RouteStrategy.BALANCED.defaultWeights(),
                new RequestFeatureExtractor().extract("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", ModelOperation.CHAT_COMPLETIONS),
                semanticAssessment,
                List.of(new RoutingPlan.PlannedCandidate(m1, com.yonagi.verse.modules.llm.api.UpstreamProtocol.OPENAI_COMPAT, sc)),
                List.of(new com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter.RejectedCandidate(102L, "custom-llm", "OPTED_OUT_OF_AUTO", false)),
                3L);
        when(smartModelRouter.simulate(eq(std), eq(ModelOperation.CHAT_COMPLETIONS), any(), eq(null), any()))
                .thenReturn(richOutcome);

        LlmRouteSimulateRespDTO simResp = service.simulate(1L, 10L, chatSim);
        assertEquals(1, simResp.getRankedCandidates().size());
        assertEquals(1, simResp.getRankedCandidates().getFirst().getRank());
        assertEquals(1, simResp.getRejectedCandidates().size());
        assertEquals("OPTED_OUT_OF_AUTO", simResp.getRejectedCandidates().getFirst().getReason());
        assertEquals("HEURISTIC", simResp.getClassifierMode());
        assertEquals("SEMANTIC_HYBRID", simResp.getClassificationSource());
        assertEquals(9L, simResp.getClassifyLatencyMs());
        assertEquals("数学证明与公式推导", simResp.getSemanticInsight().getMatchedAnchorCategory());
        assertEquals(0.86D, simResp.getSemanticInsight().getTopSimilarity());

        // 4. 非法模拟操作与非法 reasoningEffort -> A000719
        LlmRouteSimulateReqDTO badOp = new LlmRouteSimulateReqDTO();
        badOp.setOperation("EMBEDDINGS");
        badOp.setPrompt("hi");
        ClientException badOpEx = assertThrows(ClientException.class, () -> service.simulate(1L, 10L, badOp));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID.code(), badOpEx.getErrorCode());

        LlmRouteSimulateReqDTO badEffort = new LlmRouteSimulateReqDTO();
        badEffort.setPrompt("hi");
        badEffort.setReasoningEffort("extreme");
        ClientException badEffEx = assertThrows(ClientException.class, () -> service.simulate(1L, 10L, badEffort));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID.code(), badEffEx.getErrorCode());
    }

    @Test
    void getPolicyExcludesNonChatServicesFromModelsAndPricePercentiles() {
        TenantSnapshot std = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.requireMember(1L, 10L)).thenReturn(std);
        when(policyMapper.selectOne(any())).thenReturn(null);

        LlmServiceDO embed = LlmServiceDO.builder()
                .serviceId(201L).tenantId(10L).name("embed-small").provider("openai").modelName("text-embedding-3-small").status(1).build();
        LlmServiceDO lowChat = LlmServiceDO.builder()
                .serviceId(202L).tenantId(10L).name("corp-base").provider("custom").modelName("corp-base-v1").status(1).build();
        LlmServiceDO highChat = LlmServiceDO.builder()
                .serviceId(203L).tenantId(10L).name("corp-alpha").provider("custom").modelName("corp-alpha-v1").status(1).build();
        when(serviceMapper.selectList(any())).thenReturn(List.of(embed, lowChat, highChat));

        LlmServiceCapabilityDO embedCap = new LlmServiceCapabilityDO();
        embedCap.setServiceId(201L);
        embedCap.setOperation(ModelOperation.EMBEDDINGS.name());
        embedCap.setEnabled(1);
        LlmServiceCapabilityDO chatCap1 = new LlmServiceCapabilityDO();
        chatCap1.setServiceId(202L);
        chatCap1.setOperation(ModelOperation.CHAT_COMPLETIONS.name());
        chatCap1.setEnabled(1);
        LlmServiceCapabilityDO chatCap2 = new LlmServiceCapabilityDO();
        chatCap2.setServiceId(203L);
        chatCap2.setOperation(ModelOperation.RESPONSES.name());
        chatCap2.setEnabled(1);
        when(capabilityMapper.selectList(any())).thenReturn(List.of(embedCap, chatCap1, chatCap2));
        when(metadataService.tagsByServiceIds(any())).thenReturn(Map.of());
        when(profileMapper.selectList(any())).thenReturn(List.of());
        when(pricingResolver.resolveBatch(eq(10L), any(), any())).thenReturn(Map.of(
                201L, new com.yonagi.verse.modules.usage.api.PricingSnapshot(
                        1L, com.yonagi.verse.modules.usage.api.BillingMode.TOKEN, "CNY",
                        com.yonagi.verse.modules.usage.api.PricePeriodType.BASE, null,
                        new java.math.BigDecimal("1"), new java.math.BigDecimal("1"),
                        new java.math.BigDecimal("1"), null, java.time.Instant.EPOCH, null),
                202L, new com.yonagi.verse.modules.usage.api.PricingSnapshot(
                        2L, com.yonagi.verse.modules.usage.api.BillingMode.TOKEN, "CNY",
                        com.yonagi.verse.modules.usage.api.PricePeriodType.BASE, null,
                        new java.math.BigDecimal("100"), new java.math.BigDecimal("100"),
                        new java.math.BigDecimal("200"), null, java.time.Instant.EPOCH, null),
                203L, new com.yonagi.verse.modules.usage.api.PricingSnapshot(
                        3L, com.yonagi.verse.modules.usage.api.BillingMode.TOKEN, "CNY",
                        com.yonagi.verse.modules.usage.api.PricePeriodType.BASE, null,
                        new java.math.BigDecimal("300"), new java.math.BigDecimal("300"),
                        new java.math.BigDecimal("600"), null, java.time.Instant.EPOCH, null)));

        LlmRoutePolicyRespDTO view = service.getPolicy(1L, 10L);
        assertEquals(2, view.getModels().size());
        assertEquals(202L, view.getModels().get(0).getServiceId());
        assertEquals(1, view.getModels().get(0).getEffectiveTier());
        assertEquals(203L, view.getModels().get(1).getServiceId());
        assertEquals(3, view.getModels().get(1).getEffectiveTier());
    }

    private TenantSnapshot tenant(Long id, TenantPlanTier tier) {
        return new TenantSnapshot(id, "team", "TEAM", tier, 1L, 1L, 1, 600, 100_000, 1, 1, 1);
    }

    private UserDirectoryPort.UserProfileView activeUser(Long id) {
        return new UserDirectoryPort.UserProfileView(id, "admin", "Admin", null, 1, 0, 10L);
    }

    private LlmRoutePolicyUpdateReqDTO validPolicyReq(long expectedVersion) {
        LlmRoutePolicyUpdateReqDTO req = new LlmRoutePolicyUpdateReqDTO();
        req.setEnabled(true);
        req.setDefaultStrategy("BALANCED");
        req.setSessionStickinessEnabled(true);
        req.setStickinessTtlSeconds(1800);
        req.setMaxFailoverAttempts(3);
        req.setUnpricedModelPolicy("MEDIAN_FALLBACK");
        req.setShadowModeEnabled(false);
        req.setExpectedVersion(expectedVersion);
        return req;
    }
}
